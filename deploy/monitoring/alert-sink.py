#!/usr/bin/env python3
"""Minimal Alertmanager webhook sink (stdlib only).

The monitoring compose stack routes Alertmanager notifications here so a firing
alert is not only visible in the Alertmanager UI. Payloads are appended as
JSON Lines to ALERT_SINK_FILE (default /data/alerts.jsonl).
"""
import json
import os
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

OUT = Path(os.environ.get("ALERT_SINK_FILE", "/data/alerts.jsonl"))


class Handler(BaseHTTPRequestHandler):
    def _send(self, code: int, body: bytes, content_type: str = "text/plain") -> None:
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self) -> None:  # noqa: N802 (stdlib naming)
        if self.path == "/healthz":
            self._send(200, b"ok")
        else:
            self._send(404, b"not found")

    def do_POST(self) -> None:  # noqa: N802
        if self.path != "/alerts":
            self._send(404, b"not found")
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = 0
        if length <= 0 or length > 5 * 1024 * 1024:
            self._send(400, b"invalid content length")
            return
        try:
            payload = json.loads(self.rfile.read(length).decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            self._send(400, b"invalid json")
            return
        OUT.parent.mkdir(parents=True, exist_ok=True)
        record = {"receivedAt": int(time.time()), "payload": payload}
        with OUT.open("a", encoding="utf-8") as fh:
            fh.write(json.dumps(record, ensure_ascii=False) + "\n")
        self._send(200, b"ok")

    def log_message(self, fmt: str, *args) -> None:
        # Keep container logs useful without dumping alert payloads.
        print("alert-sink: " + fmt % args, flush=True)


if __name__ == "__main__":
    OUT.parent.mkdir(parents=True, exist_ok=True)
    port = int(os.environ.get("ALERT_SINK_PORT", "9096"))
    print(f"alert-sink listening on :{port}, file={OUT}", flush=True)
    ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()
