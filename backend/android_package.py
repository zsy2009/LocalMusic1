"""Sign release APKs and include activation settings for legacy packages."""

import base64
import hashlib
import json
import os
import secrets
import subprocess
import tempfile
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

ASSET = "assets/musiccloud-activation.json"
SIGNING_ALIAS = "musiccloud"


def encode(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def seal_settings(authorization_id, settings, code):
    salt = secrets.token_bytes(16)
    nonce = secrets.token_bytes(12)
    key = hashlib.pbkdf2_hmac("sha256", code.encode("ascii"), salt, 210_000)
    aad = f"musiccloud-activation:v1:{authorization_id}".encode("ascii")
    ciphertext = AESGCM(key).encrypt(nonce, json.dumps(settings).encode(), aad)
    return json.dumps({
        "version": 1, "id": authorization_id, "salt": encode(salt),
        "nonce": encode(nonce), "ciphertext": encode(ciphertext),
    })


def signing_ready(config, state):
    try:
        return all(Path(path).is_file() for path in (
            config["template_apk"], config["java"], config["zipalign"], config["apksigner"],
            state / "release.p12", state / "signing-password", state / "recovery.key",
        ))
    except (KeyError, TypeError):
        return False


def build_apk(config, state, envelope, destination):
    destination.parent.mkdir(parents=True, exist_ok=True)
    child_env = dict(os.environ)
    child_env["MUSICCLOUD_APK_SIGNING_PASSWORD"] = (state / "signing-password").read_text().strip()
    process_options = {
        "check": True, "capture_output": True, "timeout": 45,
        "creationflags": getattr(subprocess, "CREATE_NO_WINDOW", 0),
    }
    with tempfile.TemporaryDirectory(dir=destination.parent) as workspace:
        workspace = Path(workspace)
        unsigned = workspace / "unsigned.apk"
        aligned = workspace / "aligned.apk"
        signed = workspace / "signed.apk"
        with ZipFile(config["template_apk"]) as template, ZipFile(unsigned, "w") as output:
            for entry in template.infolist():
                name = entry.filename.upper()
                if entry.filename == ASSET or (
                    name.startswith("META-INF/") and name.endswith((".SF", ".RSA", ".DSA", ".EC"))
                ):
                    continue
                output.writestr(entry, template.read(entry))
            if envelope is not None:
                output.writestr(ASSET, envelope, compress_type=ZIP_DEFLATED)
        subprocess.run([config["zipalign"], "-P", "16", "-f", "4", str(unsigned), str(aligned)],
                       **process_options)
        signer = [config["java"], "-jar", config["apksigner"]]
        subprocess.run(signer + [
            "sign", "--ks", str(state / "release.p12"), "--ks-key-alias", SIGNING_ALIAS,
            "--ks-pass", "env:MUSICCLOUD_APK_SIGNING_PASSWORD", "--out", str(signed), str(aligned),
        ], env=child_env, **process_options)
        subprocess.run(signer + ["verify", str(signed)], **process_options)
        signed.replace(destination)
