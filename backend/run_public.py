"""Start MusicCloud with IPv4 HTTP and IPv6 HTTPS on the same port."""

from __future__ import annotations

import argparse
import os
import socket
import subprocess
import sys
import time
from datetime import datetime, timedelta, timezone
from ipaddress import ip_address
from pathlib import Path

import uvicorn

BASE_DIR = Path(__file__).resolve().parent
TLS_DIR = BASE_DIR / "data" / "tls"
DEFAULT_CERT_FILE = TLS_DIR / "musiccloud-local-ipv6.crt"
DEFAULT_KEY_FILE = TLS_DIR / "musiccloud-local-ipv6.key"

if str(BASE_DIR) not in sys.path:
    sys.path.insert(0, str(BASE_DIR))


def _env_flag(name: str, default: str = "0") -> bool:
    value = os.getenv(name, default).strip().lower()
    return value not in {"0", "false", "no", "off"}


def _bind_socket(host: str, port: int) -> socket.socket:
    family = socket.AF_INET6 if ":" in host else socket.AF_INET
    sock = socket.socket(family, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    if family == socket.AF_INET6 and hasattr(socket, "IPV6_V6ONLY"):
        sock.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 1)
    sock.bind((host, port))
    sock.set_inheritable(True)
    return sock


def _ensure_tls_cert(cert_file: Path, key_file: Path) -> None:
    if cert_file.exists() and key_file.exists():
        return

    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

    TLS_DIR.mkdir(parents=True, exist_ok=True)
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)

    names: list[x509.GeneralName] = [
        x509.DNSName("localhost"),
        x509.DNSName("music.httpstakanashihoshino.org"),
        x509.IPAddress(ip_address("127.0.0.1")),
        x509.IPAddress(ip_address("::1")),
    ]
    for raw_name in os.getenv("MUSICCLOUD_TLS_DNS_NAMES", "").split(","):
        name = raw_name.strip()
        if name:
            names.append(x509.DNSName(name))

    subject = issuer = x509.Name(
        [
            x509.NameAttribute(NameOID.COMMON_NAME, "MusicCloud local IPv6"),
        ]
    )
    now = datetime.now(timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(issuer)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(days=1))
        .not_valid_after(now + timedelta(days=825))
        .add_extension(x509.SubjectAlternativeName(names), critical=False)
        .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
        .sign(key, hashes.SHA256())
    )

    key_file.write_bytes(
        key.private_bytes(
            encoding=serialization.Encoding.PEM,
            format=serialization.PrivateFormat.TraditionalOpenSSL,
            encryption_algorithm=serialization.NoEncryption(),
        )
    )
    cert_file.write_bytes(cert.public_bytes(serialization.Encoding.PEM))


def _serve(protocol: str, host: str, port: int, cert_file: Path, key_file: Path) -> None:
    # The common public WSS listener is started by deployment/android/start-home.ps1.
    # Separate IPv4/IPv6 workers must not silently create parallel room registries.
    os.environ["MUSICCLOUD_TOGETHER"] = "0"
    sock = _bind_socket(host, port)
    config_kwargs = {"app": "main:app", "host": host, "port": port}
    if protocol == "https":
        config_kwargs["ssl_certfile"] = str(cert_file)
        config_kwargs["ssl_keyfile"] = str(key_file)

    print(f"MusicCloud {protocol.upper()} listening on {host}:{port}", flush=True)
    server = uvicorn.Server(uvicorn.Config(**config_kwargs))
    server.run(sockets=[sock])


def _terminate(processes: list[subprocess.Popen]) -> None:
    for proc in processes:
        if proc.poll() is None:
            proc.terminate()
    deadline = time.time() + 8
    for proc in processes:
        while proc.poll() is None and time.time() < deadline:
            time.sleep(0.1)
        if proc.poll() is None:
            proc.kill()


def _run_parent(port: int, cert_file: Path, key_file: Path) -> int:
    _ensure_tls_cert(cert_file, key_file)

    base_env = os.environ.copy()
    base_env.setdefault("PYTHONPATH", str(BASE_DIR.parent / ".venv" / "Lib" / "site-packages"))

    ipv4_env = base_env.copy()
    ipv4_env["MUSICCLOUD_DISABLE_SCHEDULER"] = "0"

    ipv6_env = base_env.copy()
    ipv6_env["MUSICCLOUD_DISABLE_SCHEDULER"] = "1"

    script = str(Path(__file__).resolve())
    processes = [
        subprocess.Popen([sys.executable, script, "--child", "ipv6-https"], cwd=str(BASE_DIR), env=ipv6_env),
        subprocess.Popen([sys.executable, script, "--child", "ipv4-http"], cwd=str(BASE_DIR), env=ipv4_env),
    ]

    try:
        while True:
            for proc in processes:
                return_code = proc.poll()
                if return_code is not None:
                    _terminate(processes)
                    return return_code
            time.sleep(1)
    except KeyboardInterrupt:
        _terminate(processes)
        return 130


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--child", choices=["ipv4-http", "ipv6-https"])
    args = parser.parse_args()

    port = int(os.getenv("MUSICCLOUD_PORT", "8000"))
    cert_file = Path(os.getenv("MUSICCLOUD_IPV6_SSL_CERTFILE", str(DEFAULT_CERT_FILE)))
    key_file = Path(os.getenv("MUSICCLOUD_IPV6_SSL_KEYFILE", str(DEFAULT_KEY_FILE)))

    if _env_flag("MUSICCLOUD_RELOAD", "0"):
        raise SystemExit("MUSICCLOUD_RELOAD is not supported for mixed IPv4 HTTP / IPv6 HTTPS mode.")

    if args.child == "ipv4-http":
        _serve("http", os.getenv("MUSICCLOUD_IPV4_HOST", "0.0.0.0"), port, cert_file, key_file)
        return 0
    if args.child == "ipv6-https":
        _serve("https", os.getenv("MUSICCLOUD_IPV6_HOST", "::"), port, cert_file, key_file)
        return 0

    return _run_parent(port, cert_file, key_file)


if __name__ == "__main__":
    raise SystemExit(main())
