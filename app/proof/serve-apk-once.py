#!/usr/bin/env python3
"""Serve one APK at an unguessable path, on the tailnet address only, until it has been fetched or time runs out.

    app/proof/serve-apk-once.py APK [--host HOST] [--port 8651] [--seconds 600]

Prints the URL (the path is random, so nothing else on the tailnet can fetch it by guessing). Used to
get a build onto the phone through the phone's own downloader and installer when ADB is not reachable.
HOST defaults to the host of this machine's cockpit.backendUrl (tools/local-config.sh, T-274).
"""
import argparse
import http.server
import secrets
import subprocess
import sys
import threading
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("apk", type=Path)
parser.add_argument("--host", default=None)
parser.add_argument("--port", type=int, default=8651)
parser.add_argument("--seconds", type=int, default=600)
args = parser.parse_args()
if args.host is None:
    from urllib.parse import urlsplit
    tool = Path(__file__).resolve().parents[2] / "tools" / "local-config.sh"
    found = subprocess.run(["bash", str(tool), "cockpit.backendUrl"], capture_output=True, text=True)
    if found.returncode != 0:
        sys.exit(found.stderr.strip() + " Or pass --host.")
    args.host = urlsplit(found.stdout.strip()).hostname
token = secrets.token_urlsafe(18)
path = f"/{token}/radio.apk"
data = args.apk.read_bytes()


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != path:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/vnd.android.package-archive")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
        threading.Thread(target=server.shutdown, daemon=True).start()

    def log_message(self, *_):
        pass


server = http.server.ThreadingHTTPServer((args.host, args.port), Handler)
threading.Timer(args.seconds, server.shutdown).start()
print(f"http://{args.host}:{args.port}{path}", flush=True)
server.serve_forever()
print("served" if server.socket.fileno() else "done", file=sys.stderr)
