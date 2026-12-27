"""Disposable loopback site for Playwright. No import of main, .env or production storage."""
import os
import asyncio
import secrets
import socket
import subprocess
import sys
import tempfile
import threading
import time
import wave
from pathlib import Path

import uvicorn
from fastapi import FastAPI, Request
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles

root = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(root / "backend"))
os.environ["JWT_SECRET_KEY"] = secrets.token_hex(32)
from auth import create_access_token, decode_token
from together import Together
from test_together import TestDatabase

db = TestDatabase()
db.users["carol"] = (9, "carol", "User", True)
app = FastAPI()
api = Together(db.connect, lambda *args: None, lambda c, u, s: {"UserID":db.users[u][0]}, decode_token)
api.enabled = True
api.stop_file = Path(__file__).parent / "test-only.disabled"
api._catalog = lambda ids: {i: 45000 for i in ids}
app.include_router(api.router)


@app.get("/test-login/{name}")
def token(name: str):
    return {"access":create_access_token({"sub":name})}


@app.get("/api/stream/{sid}")
def stream(sid: int):
    return FileResponse(track, media_type="audio/wav")


@app.get("/api/{path:path}")
def query(path: str, request: Request):
    if path == "users/me":
        name = decode_token(request.headers["authorization"].split()[-1])["sub"]
        return {"Username":name, "UserID":db.users[name][0], "IsActive":True}
    if path == "songs":
        return [dict(SongID=i, Title=f"Track {i}", Album="Together", Artists=["Demo"],
                     Duration=45, Folder="") for i in range(1,4)]
    if path == "together/config":
        return {"enabled":True}
    if path == "users/me/last-played":
        return {"song_id":1}
    if path.startswith("song_info/"):
        return {"available_qualities":["original"]}
    if path.startswith("lyrics/"):
        return {"lyrics":""}
    return []


app.mount("/", StaticFiles(directory=root / "frontend", html=True))
if __name__ == "__main__":
    if sys.platform == "win32":
        # Chrome routinely cancels speculative range requests on track change.
        asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())
    with tempfile.TemporaryDirectory() as folder, socket.socket() as sock:
        track = Path(folder) / "silence.wav"
        with wave.open(str(track), "wb") as f:
            f.setparams((1, 2, 44100, 0, "NONE", ""))
            f.writeframes(bytes(44100*2*45))
        sock.bind(("127.0.0.1", 0))
        origin = f"http://127.0.0.1:{sock.getsockname()[1]}"
        api.origins = {origin}
        server = uvicorn.Server(uvicorn.Config(app, access_log=False, log_level="error"))
        def serve():
            with asyncio.Runner(loop_factory=asyncio.SelectorEventLoop) as runner:
                runner.run(server.serve(sockets=[sock]))
        thread = threading.Thread(target=serve, daemon=True)
        thread.start()
        try:
            for _ in range(200):
                if server.started:
                    break
                time.sleep(.025)
            chrome = ["node", str(root/"tools/test-together-web.cjs"), origin]
            if "--android" not in sys.argv:
                subprocess.run(chrome, check=True, timeout=90)
            else:
                bridge = Path(folder)/"test.invite"
                with subprocess.Popen(chrome, env=dict(os.environ, TOGETHER_BRIDGE=str(bridge))) as host:
                    try:
                        for _ in range(400):
                            if bridge.is_file() and bridge.stat().st_size:
                                break
                            if host.poll() is not None:
                                raise RuntimeError("Web fixture exited")
                            time.sleep(.1)
                        env = dict(os.environ, TOGETHER_TEST_ORIGIN=origin, TOGETHER_TEST_INVITE=bridge.read_text())
                        subprocess.run([os.environ["TOGETHER_GRADLE"], "--offline", ":app:testDebugUnitTest",
                                        "--rerun"], env=env,
                                       cwd=root/"android", check=True, timeout=220)
                        if host.wait(timeout=30):
                            raise RuntimeError("Web interop check failed")
                    finally:
                        if host.poll() is None:
                            host.terminate()
        finally:
            server.should_exit = True
            thread.join(timeout=5)
