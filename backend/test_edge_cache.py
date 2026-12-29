import hashlib
import io
import os
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from fastapi import HTTPException
from edge_cache import Edge, key_for

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deployment/public"))
import cache_worker as worker
from install_cache import render


class EdgeTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        (self.root / "relay-token").write_bytes(os.urandom(32))
        self.edge = Edge(self.root, None)
        self.data = b"test audio" * 100
        self.path = self.root / "test.wav"
        self.path.write_bytes(self.data)
        self.stat = self.path.stat()
        self.key = key_for(1, self.path, self.stat)
        self.enterContext(patch.object(worker, "ROOT", self.root))
        self.job = dict(key=self.key, size=len(self.data), urgent=True)

    def test_private_worker(self):
        req = SimpleNamespace(headers={}, client=SimpleNamespace(host="127.0.0.1"))
        with self.assertRaises(HTTPException):
            self.edge.check(req)
        req.headers["x-mc-worker"] = self.edge.secret
        self.edge.check(req)
        req.client.host = "192.0.2.1"
        with self.assertRaises(HTTPException):
            self.edge.check(req)

    def test_redirect_trust_and_timeout(self):
        req = SimpleNamespace(scope={}, headers={"x-mc-edge": "1"})
        self.edge.report(dict(ready=[self.key]))
        def hit():
            return self.edge.hit(req, 1, self.path, self.stat)
        self.assertIsNone(hit())
        req.scope["mc_proxy"] = True
        self.assertEqual(hit(), "/_mc_audio/" + self.key)
        self.edge.paused = True
        self.assertIsNone(hit())
        self.edge.paused = False
        self.edge.seen -= 20
        self.assertIsNone(hit())

    def test_plan_and_verified_download(self):
        self.edge.plan = {self.key: (self.path, len(self.data), True, 1)}
        self.assertEqual(self.edge.report(dict(ready=[]))["jobs"], [self.job])
        output = self.edge.download(self.key)
        self.assertEqual(output.headers["x-mc-sha256"], hashlib.sha256(self.data).hexdigest())
        client = worker.Worker()
        client.next_poll = float("inf")
        for bad in (True, False):
            response = io.BytesIO(self.data)
            response.getheader = lambda name: output.headers[name] if not bad or name == "Content-Length" else "bad"
            with patch.object(worker, "request", return_value=response):
                if bad:
                    with self.assertRaises(ValueError):
                        client.fill(self.job)
                    self.assertFalse(worker.inventory())
                else:
                    client.fill(self.job)
        self.assertEqual((self.root / self.key).read_bytes(), self.data)
        self.assertFalse(list(self.root.glob("*.part")))
        self.assertFalse(self.edge.report(dict(ready=[self.key]))["jobs"])

    def test_eviction(self):
        f = self.root / self.key
        f.write_bytes(self.data)
        with patch.object(worker, "LIMIT", len(self.data)), patch.object(worker, "RESERVE", 0):
            self.assertFalse(worker.reserve([f], 1, {self.key}))
            self.assertTrue(worker.reserve([f], 1, set()))
            self.assertFalse(f.exists())

    def test_relay_config(self):
        text = Path(worker.__file__).with_name("music.yuzusoft.cn.https.conf").read_text()
        rendered = render(text)
        self.assertEqual(rendered, render(rendered))
        self.assertIn("internal;", rendered)
        self.assertIn("location ^~ /_mc_pull/ { return 404; }", rendered)
        self.assertEqual(rendered.count("proxy_ssl_verify on;"), 2)
