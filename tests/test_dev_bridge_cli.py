# SPDX-License-Identifier: GPL-3.0-or-later
"""Tests for tools/ipabox-dev CLI against a mock DevBridge HTTP server."""

from __future__ import annotations

import http.server
import importlib.machinery
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import urllib.parse
import zipfile

REPO_ROOT = Path(__file__).resolve().parent.parent
CLI_PATH = REPO_ROOT / "tools" / "ipabox-dev"

loader = importlib.machinery.SourceFileLoader("ipabox_dev", str(CLI_PATH))
spec = importlib.util.spec_from_loader("ipabox_dev", loader)
assert spec is not None
ipabox_dev = importlib.util.module_from_spec(spec)
loader.exec_module(ipabox_dev)

TOKEN = "deadbeef01234567"


class MockState:
    def __init__(self) -> None:
        self.uploaded_zip_bytes: bytes | None = None
        self.launch_query: dict[str, list[str]] = {}
        self.clear_query: dict[str, list[str]] = {}
        self.uninstall_query: dict[str, list[str]] = {}


def make_handler(state: MockState):
    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, format: str, *args) -> None:  # noqa: A002
            return

        def _check_auth(self) -> bool:
            if self.headers.get("Authorization") == f"Bearer {TOKEN}":
                return True
            self._send_json(401, {"ok": False, "error": "Unauthorized"})
            return False

        def _send_json(self, code: int, payload: dict) -> None:
            raw = json.dumps(payload).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self) -> None:  # noqa: N802
            if not self._check_auth():
                return
            parsed = urllib.parse.urlparse(self.path)
            if parsed.path == "/v1/status":
                self._send_json(200, {
                    "ok": True,
                    "version": "0.3.0",
                    "setupNeeded": False,
                    "containerRunning": True,
                    "gpuEnabled": True,
                    "hasDirectLaunchDaemon": True,
                    "bind": "0.0.0.0:8765",
                    "apps": [{
                        "bundleId": "com.example.demo",
                        "name": "Demo",
                        "version": "1.0",
                        "dataBytes": 2048,
                    }],
                })
                return
            if parsed.path == "/v1/logs":
                body = b"boot line 1\nboot line 2\n"
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            self._send_json(404, {"ok": False, "error": "Not found"})

        def do_POST(self) -> None:  # noqa: N802
            if not self._check_auth():
                return
            parsed = urllib.parse.urlparse(self.path)
            qs = urllib.parse.parse_qs(parsed.query)
            if parsed.path == "/v1/install":
                length = int(self.headers.get("Content-Length", "0"))
                state.uploaded_zip_bytes = self.rfile.read(length)
                self._send_json(200, {
                    "ok": True,
                    "bundleId": "com.example.demo",
                    "displayName": "Demo",
                    "launched": qs.get("launch") == ["1"],
                })
                return
            if parsed.path == "/v1/apps/launch":
                state.launch_query = qs
                self._send_json(200, {"ok": True, "bundleId": qs["bundleId"][0]})
                return
            if parsed.path == "/v1/apps/clear":
                state.clear_query = qs
                self._send_json(200, {"ok": True, "bundleId": qs["bundleId"][0]})
                return
            if parsed.path == "/v1/apps/uninstall":
                state.uninstall_query = qs
                self._send_json(200, {"ok": True, "bundleId": qs["bundleId"][0]})
                return
            self._send_json(404, {"ok": False, "error": "Not found"})

    return Handler


def main() -> None:
    state = MockState()
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), make_handler(state))
    port = srv.server_address[1]
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    try:
        base_args = [
            sys.executable,
            str(CLI_PATH),
            "--host", "127.0.0.1",
            "--port", str(port),
            "--token", TOKEN,
            "--no-adb-forward",
        ]

        # 1. Status
        res = subprocess.run(base_args + ["status"], check=True, capture_output=True, text=True)
        assert "IpaBox v0.3.0" in res.stdout
        assert "com.example.demo" in res.stdout

        # 2. Unauthorized check
        bad = subprocess.run(
            [sys.executable, str(CLI_PATH), "--host", "127.0.0.1", "--port", str(port),
             "--token", "wrong", "--no-adb-forward", "status"],
            capture_output=True, text=True,
        )
        assert bad.returncode != 0

        # 3. Install from .app directory
        with tempfile.TemporaryDirectory() as td:
            app_dir = Path(td) / "Demo.app"
            app_dir.mkdir()
            (app_dir / "Info.plist").write_text("<plist/>", encoding="utf-8")
            (app_dir / "Demo").write_bytes(b"\xfe\xed\xfa\xcf")
            res = subprocess.run(
                base_args + ["install", str(app_dir), "--launch"],
                check=True, capture_output=True, text=True,
            )
            assert '"launched": true' in res.stdout
            assert state.uploaded_zip_bytes is not None
            with zipfile.ZipFile(io.BytesIO(state.uploaded_zip_bytes)) as zf:
                names = set(zf.namelist())
                assert "Payload/Demo.app/Info.plist" in names
                assert "Payload/Demo.app/Demo" in names

        # 4. Clear, Launch, Uninstall, Logs
        subprocess.run(base_args + ["launch", "com.example.demo"], check=True, capture_output=True)
        assert state.launch_query.get("bundleId") == ["com.example.demo"]

        subprocess.run(base_args + ["clear", "com.example.demo"], check=True, capture_output=True)
        assert state.clear_query.get("bundleId") == ["com.example.demo"]

        subprocess.run(base_args + ["uninstall", "com.example.demo"], check=True, capture_output=True)
        assert state.uninstall_query.get("bundleId") == ["com.example.demo"]

        log_res = subprocess.run(base_args + ["logs"], check=True, capture_output=True, text=True)
        assert "boot line 2" in log_res.stdout

        print("PASS: test_dev_bridge_cli (status, auth, .app pack/install, launch, clear, uninstall, logs)")
    finally:
        srv.shutdown()
        srv.server_close()


if __name__ == "__main__":
    main()
