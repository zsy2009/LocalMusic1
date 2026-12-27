"""Sign a MusicCloud APK and publish it to GitHub and the public update service."""

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path

import requests

from sync_updates import METADATA, REPOSITORY, apk_path, validate

ROOT = Path(__file__).resolve().parents[2]
STATE = ROOT / "backend/data/android"
ORIGIN = "https://music.yuzusoft.cn"
APK_MIME = "application/vnd.android.package-archive"
sys.path.insert(0, str(ROOT / "backend"))
from android_package import SIGNING_ALIAS, build_apk


def git(*args, input=None):
    return subprocess.run(["git", "-c", f"safe.directory={ROOT.as_posix()}", *args],
                          cwd=ROOT, input=input, check=True, capture_output=True, text=True).stdout.strip()


def inspect_apk(config, apk):
    tool = Path(config["zipalign"]).with_name("aapt.exe" if os.name == "nt" else "aapt")
    output = subprocess.check_output([str(tool), "dump", "badging", str(apk)], encoding="utf-8", errors="replace")
    package = re.search(r"^package: name='org\.musiccloud\.android' versionCode='([0-9]+)' versionName='([^']+)'",
                        output, re.MULTILINE)
    if not package:
        raise ValueError("APK application ID must be org.musiccloud.android")
    return int(package[1]), package[2]


def verify_signer(config, state, apk):
    env = {**os.environ, "MUSICCLOUD_APK_SIGNING_PASSWORD": (state / "signing-password").read_text().strip()}
    keytool = Path(config["java"]).with_name("keytool.exe" if os.name == "nt" else "keytool")
    certificate = subprocess.check_output([
        str(keytool), "-exportcert", "-keystore", str(state / "release.p12"), "-alias", SIGNING_ALIAS,
        "-storepass:env", "MUSICCLOUD_APK_SIGNING_PASSWORD",
    ], env=env)
    result = subprocess.check_output([config["java"], "-jar", config["apksigner"],
                                      "verify", "--print-certs", str(apk)], text=True)
    signers = re.findall(r"certificate SHA-256 digest: ([0-9a-f]+)", result)
    if signers != [hashlib.sha256(certificate).hexdigest()]:
        raise ValueError("APK does not use the MusicCloud release signing key")


def prepare(args):
    config = json.loads((args.state / "settings.json").read_text(encoding="utf-8"))
    code, version = inspect_apk(config, args.apk)
    filename = f"MusicCloud-{args.date}-v{version}.apk"
    if args.apk.name != filename:
        signed = args.apk.with_name(filename)
        if signed.exists():
            raise ValueError(f"{signed} already exists. Pass that signed APK explicitly to resume publishing.")
        build_apk({**config, "template_apk": str(args.apk)}, args.state, None, signed)
    else:
        signed = args.apk
    verify_signer(config, args.state, signed)
    with signed.open("rb") as source:
        sha256 = hashlib.file_digest(source, "sha256").hexdigest()
    manifest = validate({
        "versionCode": code, "versionName": version, "filename": filename, "sha256": sha256,
        "size": signed.stat().st_size, "notes": args.notes.read_text(encoding="utf-8-sig").strip(),
    })
    return signed, manifest


def github_token():
    token = os.getenv("GH_TOKEN") or os.getenv("GITHUB_TOKEN")
    if token:
        return token
    credential = git("-c", "credential.interactive=never", "credential", "fill",
                     input="protocol=https\nhost=github.com\n\n")
    for field in credential.splitlines():
        if field.startswith("password="):
            return field.partition("=")[2]
    raise ValueError("Set GH_TOKEN or sign in to the GitHub Git credential manager")


def upload(session, release, name, contents, content_type, size, digest):
    existing = next((asset for asset in release["assets"] if asset["name"] == name), None)
    if existing and existing["state"] == "starter" and release["draft"]:
        session.delete(existing["url"], timeout=30).raise_for_status()
        existing = None
    if existing is None:
        if not release["draft"]:
            raise ValueError(f"Published release is missing {name}")
        api = release["upload_url"].partition("{")[0]
        response = session.post(api, params={"name": name}, data=contents,
                                headers={"Content-Type": content_type}, timeout=120)
        response.raise_for_status()
        existing = response.json()
    if existing["state"] != "uploaded" or existing["size"] != size or existing["digest"] != f"sha256:{digest}":
        raise ValueError(f"GitHub asset does not match {name}")


def check_together():
    """Verify the public proxy reaches the authenticated room endpoint, without a user token."""
    from websockets.sync.client import connect
    from websockets.exceptions import InvalidStatus

    try:
        with connect(ORIGIN.replace("https://", "wss://") + "/api/ws", origin=ORIGIN,
                     open_timeout=8, close_timeout=3) as ws:
            ws.send('{"type":"PING"}')
            reply = json.loads(ws.recv(timeout=8))
            if reply.get("type") != "ERROR" or reply.get("code") != "AUTH_REQUIRED":
                raise RuntimeError("Unexpected response from the Together authentication endpoint")
    except InvalidStatus as exc:
        raise RuntimeError(f"Together WSS upgrade failed with HTTP {exc.response.status_code}") from None
    print("Public WSS upgrade and mandatory authentication verified", flush=True)


def publish(apk, manifest):
    tag = "v" + manifest["versionName"]
    title = f"MusicCloud {manifest['versionName']}"
    if manifest["notes"].startswith(f"## {title} Beta"):
        title += " Beta"
    if tuple(map(int, manifest["versionName"].split("."))) >= (2, 2, 0):
        check_together()
    commit = git("rev-parse", "HEAD")
    base = f"https://api.github.com/repos/{REPOSITORY}/releases"
    metadata = (json.dumps(manifest, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    with requests.Session() as session:
        session.headers.update({"Authorization": f"Bearer {github_token()}",
                                "Accept": "application/vnd.github+json"})
        latest = session.get(f"{base}/latest", timeout=30)
        if latest.status_code != 404:
            latest.raise_for_status()
            latest_release = latest.json()
            previous = latest_release["tag_name"].removeprefix("v")
            if re.fullmatch(r"[0-9]+(?:\.[0-9]+){2}", previous):
                previous_parts = tuple(map(int, previous.split(".")))
                new_parts = tuple(map(int, manifest["versionName"].split(".")))
                if previous_parts > new_parts:
                    raise ValueError("A newer Android release is already published")
            if previous != manifest["versionName"] and any(a["name"] == METADATA for a in latest_release["assets"]):
                asset_url = f"https://github.com/{REPOSITORY}/releases/latest/download/{METADATA}"
                previous_metadata = requests.get(asset_url, timeout=30)
                previous_metadata.raise_for_status()
                if validate(previous_metadata.json())["versionCode"] >= manifest["versionCode"]:
                    raise ValueError("Android versionCode must increase with each release")
        git("push", f"https://github.com/{REPOSITORY}.git", f"{commit}:refs/tags/{tag}")
        response = session.get(f"{base}/tags/{tag}", timeout=30)
        if response.status_code == 404:
            listing = session.get(base, params={"per_page": 100}, timeout=30)
            listing.raise_for_status()
            release = next((item for item in listing.json() if item["tag_name"] == tag), None)
            if release is None:
                response = session.post(base, json={"tag_name": tag, "name": title,
                                                    "body": manifest["notes"], "draft": True}, timeout=30)
                response.raise_for_status()
                release = response.json()
        else:
            response.raise_for_status()
            release = response.json()
        with apk.open("rb") as source:
            upload(session, release, apk.name, source, APK_MIME, manifest["size"], manifest["sha256"])
        upload(session, release, METADATA, metadata, "application/json", len(metadata),
               hashlib.sha256(metadata).hexdigest())
        if release["draft"]:
            response = session.patch(release["url"], json={"draft": False, "make_latest": "true"}, timeout=30)
            response.raise_for_status()
            release = response.json()
        print(release["html_url"], flush=True)


def wait_for_server(manifest, seconds):
    base = f"{ORIGIN}/api/android/updates/"
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            response = requests.get(base + "latest.json", timeout=8)
            if response.ok and response.json() == manifest:
                with requests.get(base + apk_path(manifest).as_posix(), stream=True, timeout=30,
                                  allow_redirects=False) as apk:
                    apk.raise_for_status()
                    if apk.status_code != 200:
                        raise RuntimeError("Update server did not return the full APK")
                    digest, size = hashlib.sha256(), 0
                    for chunk in apk.iter_content(256 * 1024):
                        size += len(chunk)
                        if size > manifest["size"]:
                            raise RuntimeError("Published APK exceeds the package size")
                        digest.update(chunk)
                    if size != manifest["size"] or digest.hexdigest() != manifest["sha256"]:
                        raise RuntimeError("Update channel APK size or SHA-256 does not match GitHub")
                    print(f"Verified {manifest['filename']} ({size} bytes, SHA-256 matched)", flush=True)
                    return
        except (requests.RequestException, ValueError):
            pass
        time.sleep(5)
    raise RuntimeError("GitHub Release is published, but the HTTPS update service has not synchronized yet")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path, help="Gradle unsigned APK or an already prepared release APK")
    parser.add_argument("--notes", type=Path, required=True, help="UTF-8 release notes")
    parser.add_argument("--state", type=Path, default=STATE, help="Directory containing the release signing settings")
    parser.add_argument("--date", default=datetime.now(timezone(timedelta(hours=8))).strftime("%Y%m%d"))
    parser.add_argument("--prepare-only", action="store_true", help="Sign and verify the APK without publishing")
    parser.add_argument("--wait", type=int, default=180, help="Seconds to wait for the update server")
    args = parser.parse_args()
    datetime.strptime(args.date, "%Y%m%d")
    signed, manifest = prepare(args)
    print(f"{signed}  sha256:{manifest['sha256']}", flush=True)
    if not args.prepare_only:
        publish(signed, manifest)
        if args.wait > 0:
            wait_for_server(manifest, args.wait)


if __name__ == "__main__":
    main()
