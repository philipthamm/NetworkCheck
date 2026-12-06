#!/usr/bin/env python3
import argparse
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path


MAX_CONFIG_BYTES = 64 * 1024


def read_config(path):
    with path.open("rb") as stream:
        body = stream.read(MAX_CONFIG_BYTES + 1)
    if len(body) > MAX_CONFIG_BYTES:
        raise ValueError("Configuration exceeds 64 KiB.")
    data = json.loads(body.decode("utf-8"))
    if not isinstance(data, dict) or type(data.get("version")) is not int or data["version"] != 1:
        raise ValueError("Expected configuration version 1.")
    return body


class ConfigHandler(BaseHTTPRequestHandler):
    def setup(self):
        self.request.settimeout(4)
        super().setup()

    def do_GET(self):
        self.serve_config(send_body=True)

    def do_HEAD(self):
        self.serve_config(send_body=False)

    def serve_config(self, send_body):
        if self.path != "/config.json":
            self.send_error(404)
            return
        try:
            body = read_config(self.server.config)
        except (OSError, ValueError):
            self.send_error(503, "Configuration unavailable")
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if send_body:
            self.wfile.write(body)

    def log_request(self, *args):
        pass


def main():
    parser = argparse.ArgumentParser(description="Serve read-only NetworkCheck configuration.")
    parser.add_argument("--config", type=Path, default=Path("/etc/networkcheck/config.json"))
    parser.add_argument("--bind", default="0.0.0.0", help="IPv4 listen address")
    parser.add_argument("--port", type=int, default=8769)
    args = parser.parse_args()
    with ThreadingHTTPServer((args.bind, args.port), ConfigHandler) as server:
        server.config = args.config
        server.serve_forever()


if __name__ == "__main__":
    main()
