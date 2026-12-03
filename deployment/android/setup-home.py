"""Create or reuse the Windows keys and prepare the relay deployment settings."""

import argparse
import base64
import hashlib
import ipaddress
import json
import os
import re
import secrets
import shutil
import subprocess
from datetime import datetime, timedelta, timezone
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

PROJECT = Path(__file__).resolve().parents[2]
HOST = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+\Z")


def write_secret(path, data):
    with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "wb") as output:
        output.write(data)


def protect_state(state):
    if os.name != "nt":
        state.chmod(0o700)
        return
    identity = subprocess.check_output(["whoami", "/user", "/fo", "csv", "/nh"])
    sid = re.search(rb"S-1-(?:[0-9]+-)*[0-9]+", identity)
    if sid is None:
        raise RuntimeError("Cannot identify the Windows account that owns the Android state.")
    owner = "*" + sid[0].decode("ascii")
    subprocess.run(["icacls", str(state), "/inheritance:r", "/grant:r",
                    owner + ":(OI)(CI)F", "*S-1-5-18:(OI)(CI)F", "*S-1-5-32-544:(OI)(CI)F"],
                   check=True, capture_output=True)


def pem_key(key):
    return key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                             serialization.NoEncryption())


def certificate(subject, issuer, public_key, lifetime):
    now = datetime.now(timezone.utc)
    return (x509.CertificateBuilder().subject_name(subject).issuer_name(issuer)
            .public_key(public_key).serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(days=1)).not_valid_after(now + lifetime)
            .add_extension(x509.SubjectKeyIdentifier.from_public_key(public_key), critical=False))


def prepare_tls(state, host, renew):
    ca_file, ca_key_file = state / "ca.pem", state / "ca-key.pem"
    if not ca_file.exists() and not ca_key_file.exists():
        key = ec.generate_private_key(ec.SECP256R1())
        name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "MusicCloud Android CA")])
        root = (certificate(name, name, key.public_key(), timedelta(days=3650))
                .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
                .add_extension(x509.KeyUsage(digital_signature=False, content_commitment=False,
                                             key_encipherment=False, data_encipherment=False,
                                             key_agreement=False, key_cert_sign=True, crl_sign=True,
                                             encipher_only=False, decipher_only=False), critical=True)
                .sign(key, hashes.SHA256()))
        write_secret(ca_key_file, pem_key(key))
        ca_file.write_bytes(root.public_bytes(serialization.Encoding.PEM))

    root = x509.load_pem_x509_certificate(ca_file.read_bytes())
    root_key = serialization.load_pem_private_key(ca_key_file.read_bytes(), password=None)
    cert_path, key_path = state / "server.pem", state / "server-key.pem"
    if cert_path.is_file() and key_path.is_file() and not renew:
        current = x509.load_pem_x509_certificate(cert_path.read_bytes())
        names = current.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
        if host in names.get_values_for_type(x509.DNSName) and current.not_valid_after_utc > datetime.now(timezone.utc) + timedelta(days=14):
            return
    if not key_path.exists():
        write_secret(key_path, pem_key(ec.generate_private_key(ec.SECP256R1())))
    key = serialization.load_pem_private_key(key_path.read_bytes(), password=None)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, host)])
    leaf = (certificate(name, root.subject, key.public_key(), timedelta(days=365))
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
            .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(root_key.public_key()), critical=False)
            .add_extension(x509.SubjectAlternativeName([x509.DNSName(host)]), critical=False)
            .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
            .sign(root_key, hashes.SHA256()))
    pending = cert_path.with_suffix(".pending")
    pending.write_bytes(leaf.public_bytes(serialization.Encoding.PEM))
    pending.replace(cert_path)


def prepare_signing(state, java_home):
    password_file = state / "signing-password"
    if not password_file.exists():
        if (state / "release.p12").exists():
            raise RuntimeError("Restore the signing password before using the existing keystore.")
        write_secret(password_file, secrets.token_urlsafe(32).encode("ascii"))
    if not (state / "release.p12").exists():
        env = dict(os.environ, MUSICCLOUD_APK_SIGNING_PASSWORD=password_file.read_text().strip())
        keytool = java_home / "bin" / ("keytool.exe" if os.name == "nt" else "keytool")
        subprocess.run([str(keytool), "-genkeypair", "-keystore", str(state / "release.p12"),
                        "-storetype", "PKCS12", "-storepass:env", "MUSICCLOUD_APK_SIGNING_PASSWORD",
                        "-keyalg", "RSA", "-keysize", "3072", "-validity", "10000",
                        "-alias", "musiccloud", "-dname", "CN=MusicCloud Android"], check=True, env=env)


def relay_identity(state, config, public_key):
    kind, encoded_key, *_ = public_key.read_text(encoding="ascii").split()
    if kind != "ecdsa-sha2-nistp256":
        raise ValueError("Provide the relay's ECDSA P-256 public host key.")
    fingerprint = base64.b64encode(hashlib.sha256(base64.b64decode(encoded_key, validate=True)).digest())
    ssh_host = config["ipv4"]
    known_host = ssh_host if config["ssh_port"] == 22 else f"[{ssh_host}]:{config['ssh_port']}"
    (state / "relay.known_hosts").write_text(f"{known_host} {kind} {encoded_key}\n", encoding="ascii")
    return "SHA256:" + fingerprint.rstrip(b"=").decode("ascii")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state", type=Path, default=PROJECT / "backend" / "data" / "android")
    parser.add_argument("--ipv4", type=ipaddress.IPv4Address, required=True)
    parser.add_argument("--ssh-port", type=int, default=2222)
    parser.add_argument("--relay-port", type=int, default=18443)
    parser.add_argument("--https-host", default="musiccloud.home.arpa")
    parser.add_argument("--relay-key", type=Path)
    parser.add_argument("--export-relay", type=Path)
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--sdk", type=Path, required=True)
    parser.add_argument("--renew-tls", action="store_true")
    args = parser.parse_args()
    host = args.https_host.lower()
    if not HOST.fullmatch(host) or len(host) > 253:
        parser.error("Set --https-host to a valid DNS name.")
    try:
        ipaddress.ip_address(host)
    except ValueError:
        pass
    else:
        parser.error("--https-host must be a DNS name.")
    if min(args.ssh_port, args.relay_port) < 1024 or max(args.ssh_port, args.relay_port) > 65535 or args.ssh_port == args.relay_port:
        parser.error("Choose two distinct ports between 1024 and 65535.")

    state = args.state.resolve()
    state.mkdir(parents=True, exist_ok=True)
    protect_state(state)
    settings_file = state / "settings.json"
    previous = json.loads(settings_file.read_text(encoding="utf-8")) if settings_file.exists() else {}
    config = {
        "ipv4": str(args.ipv4), "ssh_port": args.ssh_port, "relay_port": args.relay_port, "https_host": host,
        "java": str(args.java_home.resolve() / "bin" / ("java.exe" if os.name == "nt" else "java")),
        "zipalign": str(args.sdk.resolve() / "build-tools" / "35.0.0" / ("zipalign.exe" if os.name == "nt" else "zipalign")),
        "apksigner": str(args.sdk.resolve() / "build-tools" / "35.0.0" / "lib" / "apksigner.jar"),
        "template_apk": str(state / "template.apk"),
    }
    if (state / "authorizations.sqlite").exists() and any(
        previous.get(field) != config[field] for field in ("ipv4", "ssh_port", "relay_port", "https_host")
    ):
        parser.error("This state already has authorization records. Use a separate state folder to change the relay or HTTPS domain.")
    prepare_tls(state, host, args.renew_tls)
    if not (state / "recovery.key").exists():
        write_secret(state / "recovery.key", secrets.token_bytes(32))
    if not (state / "relay-token").exists():
        write_secret(state / "relay-token", secrets.token_urlsafe(32).encode("ascii"))
    if not (state / "home_ed25519").exists():
        subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", "musiccloud-home",
                        "-f", str(state / "home_ed25519")], check=True)
    prepare_signing(state, args.java_home)
    if args.relay_key:
        config["ssh_fingerprint"] = relay_identity(state, config, args.relay_key)
    elif (previous.get("ipv4"), previous.get("ssh_port")) == (config["ipv4"], config["ssh_port"]):
        config["ssh_fingerprint"] = previous.get("ssh_fingerprint")
    pending = settings_file.with_suffix(".pending")
    pending.write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")
    pending.replace(settings_file)

    if args.export_relay:
        export = args.export_relay
        export.mkdir(parents=True, exist_ok=True)
        relay_config = {key: config[key] for key in ("ssh_port", "relay_port", "https_host")}
        (export / "relay.json").write_text(json.dumps(relay_config) + "\n", encoding="utf-8")
        for source, target in (("ca.pem", "ca.pem"), ("relay-token", "relay-token"), ("home_ed25519.pub", "home.pub")):
            shutil.copyfile(state / source, export / target)
    print(f"MusicCloud Android state ready at {state}")


if __name__ == "__main__":
    main()
