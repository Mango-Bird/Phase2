#!/usr/bin/env python3
"""Serve only the four C11 raw files to a private artifact handoff runner."""

import argparse
import hmac
import os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path


RUNS = ("load-run-01", "load-run-02", "load-run-03", "hot-wallet-run-01")


def handler(root: Path, token: str):
    files = {f"/{run}": root / run / "k6_raw.csv" for run in RUNS}

    class TransferHandler(BaseHTTPRequestHandler):
        server_version = "C11PrivateTransfer/1"

        def do_HEAD(self):
            self._serve(False)

        def do_GET(self):
            self._serve(True)

        def _serve(self, include_body: bool):
            supplied = self.headers.get("Authorization", "")
            expected = f"Bearer {token}"
            if not hmac.compare_digest(supplied, expected):
                self.send_error(401)
                return
            path = files.get(self.path)
            if path is None or not path.is_file():
                self.send_error(404)
                return
            size = path.stat().st_size
            self.send_response(200)
            self.send_header("Content-Type", "text/csv")
            self.send_header("Content-Length", str(size))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            if include_body:
                with path.open("rb") as source:
                    while chunk := source.read(1024 * 1024):
                        self.wfile.write(chunk)

        def log_message(self, fmt, *args):
            # The request path is bounded and the Authorization header is never logged.
            print(f"{self.client_address[0]} {fmt % args}", flush=True)

    return TransferHandler


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", default=18765, type=int)
    args = parser.parse_args()
    token = os.environ.get("C11_B_TRANSFER_TOKEN", "")
    if len(token) < 32:
        raise SystemExit("C11_B_TRANSFER_TOKEN must contain at least 32 characters")
    missing = [run for run in RUNS if not (args.root / run / "k6_raw.csv").is_file()]
    if missing:
        raise SystemExit(f"missing raw evidence: {', '.join(missing)}")
    server = ThreadingHTTPServer((args.host, args.port), handler(args.root.resolve(), token))
    print(f"serving {len(RUNS)} bounded objects on {args.host}:{args.port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
