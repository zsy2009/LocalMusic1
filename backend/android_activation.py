"""Android authorization records and the admin and relay endpoints."""

import hashlib
import hmac
import json
import logging
import os
import secrets
import sqlite3
import subprocess
import uuid
from contextlib import closing, contextmanager
from datetime import datetime, timezone
from pathlib import Path
from zipfile import BadZipFile

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from fastapi import APIRouter, Depends, Header, HTTPException, Response
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field

from android_package import build_apk, encode, seal_settings, signing_ready

DEFAULT_STATE = Path(__file__).resolve().parent / "data" / "android"
ADMIN_PATH = "/api/admin/android-authorizations"
PRIVATE_HEADERS = {"Cache-Control": "no-store"}
LOGGER = logging.getLogger(__name__)


class PhoneName(BaseModel):
    name: str = Field(min_length=1, max_length=60)


class RelayCredentials(BaseModel):
    id: uuid.UUID
    password: str = Field(min_length=43, max_length=43, pattern=r"^[A-Za-z0-9_-]+$")
    new_connection: bool = False


def state_directory():
    return Path(os.environ.get("MUSICCLOUD_ANDROID_STATE", DEFAULT_STATE))


def read_settings(state):
    try:
        settings = json.loads((state / "settings.json").read_text(encoding="utf-8"))
        for name in ("ipv4", "ssh_port", "ssh_fingerprint", "https_host", "relay_port"):
            if not settings[name]:
                return None
        return settings
    except (OSError, ValueError, KeyError, TypeError):
        return None


def now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


@contextmanager
def database(state):
    state.mkdir(parents=True, exist_ok=True)
    with closing(sqlite3.connect(state / "authorizations.sqlite", timeout=10)) as conn, conn:
        conn.row_factory = sqlite3.Row
        conn.execute("""
            CREATE TABLE IF NOT EXISTS authorizations (
                id TEXT PRIMARY KEY, name TEXT NOT NULL, name_key TEXT NOT NULL UNIQUE,
                created_at TEXT NOT NULL, last_connected_at TEXT, revoked_at TEXT,
                password_digest BLOB NOT NULL, package_settings TEXT NOT NULL,
                encrypted_code BLOB NOT NULL
            )
        """)
        yield conn


def row_details(row):
    return {field: row[field] for field in ("id", "name", "created_at", "last_connected_at", "revoked_at")}


def get_authorization(conn, identity):
    row = conn.execute("SELECT * FROM authorizations WHERE id = ?", (identity,)).fetchone()
    if row is None:
        raise HTTPException(404, "找不到这份授权。")
    return row


def require_active(row):
    if row["revoked_at"]:
        raise HTTPException(409, "这份授权已撤销。")


def apk_path(state, identity):
    return state / "packages" / f"{identity}.apk"


def ensure_apk(state, identity, envelope):
    destination = apk_path(state, identity)
    if destination.is_file():
        return destination
    settings = read_settings(state)
    if settings is None or not signing_ready(settings, state):
        raise HTTPException(503, "安卓开通尚未配置，请查看管理员说明。")
    try:
        build_apk(settings, state, envelope, destination)
    except (OSError, RuntimeError, ValueError, BadZipFile, subprocess.SubprocessError) as exc:
        LOGGER.error("Android APK build failed (%s)", type(exc).__name__)
        raise HTTPException(503, "APK 签名或打包失败，请检查管理员端的签名工具。") from exc
    return destination


def delivery(row, code):
    return {**row_details(row), "code": code, "filename": f"MusicCloud-{row['id'][:8]}.apk"}


def create_authorization(state, phone_name):
    name = " ".join(phone_name.split())
    if not name:
        raise HTTPException(422, "请输入手机名称。")
    settings = read_settings(state)
    if settings is None or not signing_ready(settings, state):
        raise HTTPException(503, "安卓开通尚未配置，请查看管理员说明。")

    identity = str(uuid.uuid4())
    code = f"MC1-{encode(secrets.token_bytes(16))}"
    password = encode(secrets.token_bytes(32))
    payload = {key: settings[key] for key in ("ipv4", "ssh_port", "ssh_fingerprint", "https_host", "relay_port")}
    payload["password"] = password
    envelope = seal_settings(identity, payload, code)
    nonce = secrets.token_bytes(12)
    cipher = AESGCM((state / "recovery.key").read_bytes())
    encrypted_code = nonce + cipher.encrypt(nonce, code.encode("ascii"), identity.encode("ascii"))
    ensure_apk(state, identity, envelope)

    try:
        with database(state) as conn:
            conn.execute("BEGIN IMMEDIATE")
            display_name = name
            index = 1
            while conn.execute("SELECT 1 FROM authorizations WHERE name_key = ?", (display_name.casefold(),)).fetchone():
                index += 1
                display_name = f"{name}（{index}）"
            conn.execute("""
                INSERT INTO authorizations (id, name, name_key, created_at, password_digest, package_settings, encrypted_code)
                VALUES (?, ?, ?, ?, ?, ?, ?)
            """, (identity, display_name, display_name.casefold(), now(),
                  hashlib.sha256(password.encode("ascii")).digest(), envelope, encrypted_code))
            row = get_authorization(conn, identity)
    except sqlite3.Error:
        apk_path(state, identity).unlink(missing_ok=True)
        raise
    return delivery(row, code)


def android_router(get_current_user, require_admin):
    router = APIRouter()

    def admin(user=Depends(get_current_user)):
        require_admin(user)

    @router.get("/api/android/ready", include_in_schema=False)
    def ready(response: Response):
        response.headers.update(PRIVATE_HEADERS)
        return {"service": "MusicCloud", "protocol": 1}

    @router.get(ADMIN_PATH, dependencies=[Depends(admin)])
    def list_authorizations(response: Response):
        response.headers.update(PRIVATE_HEADERS)
        state = state_directory()
        configured = read_settings(state)
        rows = []
        if (state / "authorizations.sqlite").exists():
            with database(state) as conn:
                rows = [row_details(row) for row in conn.execute("SELECT * FROM authorizations ORDER BY created_at DESC, rowid DESC")]
        return {"configured": bool(configured and signing_ready(configured, state)), "authorizations": rows}

    @router.post(ADMIN_PATH, status_code=201, dependencies=[Depends(admin)])
    def generate(request: PhoneName, response: Response):
        response.headers.update(PRIVATE_HEADERS)
        return create_authorization(state_directory(), request.name)

    @router.post(ADMIN_PATH + "/{authorization_id}/resend", dependencies=[Depends(admin)])
    def resend(authorization_id: uuid.UUID, response: Response):
        response.headers.update(PRIVATE_HEADERS)
        identity = str(authorization_id)
        state = state_directory()
        with database(state) as conn:
            row = get_authorization(conn, identity)
        require_active(row)
        encrypted_code = row["encrypted_code"]
        try:
            cipher = AESGCM((state / "recovery.key").read_bytes())
            code = cipher.decrypt(encrypted_code[:12], encrypted_code[12:], identity.encode("ascii")).decode("ascii")
        except (OSError, ValueError, InvalidTag) as exc:
            raise HTTPException(503, "无法恢复开通码，请检查开通数据的备份。") from exc
        ensure_apk(state, identity, row["package_settings"])
        return delivery(row, code)

    @router.get(ADMIN_PATH + "/{authorization_id}/apk", dependencies=[Depends(admin)])
    def download(authorization_id: uuid.UUID):
        identity = str(authorization_id)
        state = state_directory()
        with database(state) as conn:
            row = get_authorization(conn, identity)
        require_active(row)
        destination = ensure_apk(state, identity, row["package_settings"])
        return FileResponse(destination, media_type="application/vnd.android.package-archive",
                            filename=f"MusicCloud-{identity[:8]}.apk", headers=PRIVATE_HEADERS)

    @router.post(ADMIN_PATH + "/{authorization_id}/revoke", dependencies=[Depends(admin)])
    def revoke(authorization_id: uuid.UUID, response: Response):
        response.headers.update(PRIVATE_HEADERS)
        identity = str(authorization_id)
        with database(state_directory()) as conn:
            conn.execute("UPDATE authorizations SET revoked_at = COALESCE(revoked_at, ?) WHERE id = ?", (now(), identity))
            return row_details(get_authorization(conn, identity))

    @router.post("/api/android-relay/authorize", status_code=204, include_in_schema=False)
    def authorize(credentials: RelayCredentials, authorization: str = Header(default="")):
        state = state_directory()
        try:
            expected = (state / "relay-token").read_bytes().strip()
        except OSError as exc:
            raise HTTPException(503) from exc
        if not expected or not hmac.compare_digest(authorization.encode("utf-8"), b"Bearer " + expected):
            raise HTTPException(403)
        identity = str(credentials.id)
        digest = hashlib.sha256(credentials.password.encode("ascii")).digest()
        with database(state) as conn:
            row = conn.execute("SELECT password_digest, revoked_at FROM authorizations WHERE id = ?", (identity,)).fetchone()
            if row is None or row["revoked_at"] or not hmac.compare_digest(row["password_digest"], digest):
                raise HTTPException(401)
            if credentials.new_connection:
                updated = conn.execute("UPDATE authorizations SET last_connected_at = ? WHERE id = ? AND revoked_at IS NULL",
                                       (now(), identity))
                if not updated.rowcount:
                    raise HTTPException(401)
        return Response(status_code=204, headers=PRIVATE_HEADERS)

    return router
