#!/usr/bin/env python3
import argparse
import json
import sqlite3
import uuid
from contextlib import closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path


MAX_CONFIG_BYTES = 64 * 1024
MAX_REPORTS = 32
MAX_REPORT_BYTES = 640 * 1024
MAX_DIAGNOSTIC_LENGTH = 3000
RECENT_REPORTS = 20
CHECKS = {"wifi", "internet", "ipv4", "ipv6", "home", "dns", "dns_v6"}
STATUSES = ("pass", "fail", "warning", "skipped")


def initialize(path):
    with closing(sqlite3.connect(path)) as db, db:
        db.execute("CREATE TABLE IF NOT EXISTS identity (slot INTEGER PRIMARY KEY, id TEXT NOT NULL)")
        db.execute("CREATE TABLE IF NOT EXISTS results (id TEXT UNIQUE NOT NULL, ssid TEXT NOT NULL, "
                   "checked_at INTEGER NOT NULL, checks TEXT NOT NULL)")
        columns = {column[1] for column in db.execute("PRAGMA table_info(results)")}
        if "diagnostic" not in columns:
            db.execute("ALTER TABLE results ADD COLUMN diagnostic TEXT")
        db.execute("INSERT OR IGNORE INTO identity VALUES (1, ?)", (str(uuid.uuid4()),))
        return db.execute("SELECT id FROM identity WHERE slot = 1").fetchone()[0]


def report_rows(body, server_id):
    data = json.loads(body.decode("utf-8"))
    if not isinstance(data, dict) or set(data) != {"version", "serverId", "reports"}:
        raise ValueError("Invalid report batch")
    if type(data["version"]) is not int or data["version"] != 1 or data["serverId"] != server_id:
        raise ValueError("Invalid version or server identity")
    reports = data["reports"]
    if not isinstance(reports, list) or not 1 <= len(reports) <= MAX_REPORTS:
        raise ValueError("Invalid report count")
    rows = []
    for report in reports:
        if not isinstance(report, dict) or set(report) - {"diagnostic"} != {"id", "ssid", "checkedAt", "checks"}:
            raise ValueError("Invalid report")
        identifier, ssid, checked_at, checks = (report[key] for key in ("id", "ssid", "checkedAt", "checks"))
        if not isinstance(identifier, str) or str(uuid.UUID(identifier)) != identifier:
            raise ValueError("Invalid report ID")
        if not isinstance(ssid, str) or not 1 <= len(ssid.encode("utf-8")) <= 64:
            raise ValueError("Invalid Wi-Fi name")
        if type(checked_at) is not int or not 0 <= checked_at < 253402300800000:
            raise ValueError("Invalid check time")
        if not isinstance(checks, dict) or set(checks) != CHECKS or any(s not in STATUSES for s in checks.values()):
            raise ValueError("Invalid check statuses")
        diagnostic = report.get("diagnostic")
        if "diagnostic" in report and (not isinstance(diagnostic, str) or
                                       not 1 <= len(diagnostic) <= MAX_DIAGNOSTIC_LENGTH):
            raise ValueError("Invalid diagnostic")
        if diagnostic is not None:
            diagnostic.encode("utf-8")
        rows.append((identifier, ssid, checked_at,
                     json.dumps(checks, sort_keys=True, separators=(",", ":")), diagnostic))
    return rows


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
        self.serve_read(send_body=True)

    def do_HEAD(self):
        self.serve_read(send_body=False)

    def serve_read(self, send_body):
        if self.path == "/results":
            self.serve_results(send_body)
        else:
            self.serve_config(send_body)

    def serve_results(self, send_body):
        try:
            with closing(sqlite3.connect(self.server.database)) as db:
                rows = db.execute("SELECT checked_at, checks, diagnostic FROM results "
                                  "ORDER BY checked_at DESC, rowid DESC LIMIT ?", (RECENT_REPORTS,)).fetchall()
        except sqlite3.Error:
            self.send_error(503, "Result storage unavailable")
            return
        include_diagnostics = self.headers.get("X-NetworkCheck-Diagnostics") == "1"
        reports = []
        for checked_at, checks, diagnostic in rows:
            report = {"checkedAt": checked_at, "checks": json.loads(checks)}
            if include_diagnostics and diagnostic is not None:
                report["diagnostic"] = diagnostic
            reports.append(report)
        self.serve_json(json.dumps({"version": 1, "reports": reports}).encode("utf-8"), send_body)

    def do_POST(self):
        if self.path != "/results":
            self.send_error(404)
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= MAX_REPORT_BYTES or self.headers.get_content_type() != "application/json":
                raise ValueError("Invalid request body")
            rows = report_rows(self.rfile.read(length), self.server.server_id)
        except (OSError, ValueError, RecursionError):
            self.send_error(400, "Invalid results")
            return
        try:
            with closing(sqlite3.connect(self.server.database)) as db, db:
                db.executemany("INSERT OR IGNORE INTO results (id, ssid, checked_at, checks, diagnostic) VALUES (?, ?, ?, ?, ?)", rows)
                db.execute("DELETE FROM results WHERE rowid IN "
                           "(SELECT rowid FROM results ORDER BY rowid DESC LIMIT -1 OFFSET 10000)")
        except sqlite3.Error:
            self.send_error(503, "Result storage unavailable")
            return
        self.send_response(204)
        self.end_headers()

    def serve_config(self, send_body):
        if self.path != "/config.json":
            self.send_error(404)
            return
        try:
            body = read_config(self.server.config)
        except (OSError, ValueError):
            self.send_error(503, "Configuration unavailable")
            return
        self.serve_json(body, send_body)

    def serve_json(self, body, send_body):
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-NetworkCheck-Server-Id", self.server.server_id)
        self.send_header("X-NetworkCheck-Diagnostics", "1")
        self.end_headers()
        if send_body:
            self.wfile.write(body)

    def log_request(self, *args):
        pass


class HomeServer(ThreadingHTTPServer):
    def __init__(self, address, config, state_dir):
        state_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.database = state_dir / "results.db"
        self.server_id = initialize(self.database)
        self.config = config
        super().__init__(address, ConfigHandler)


def main():
    parser = argparse.ArgumentParser(description="Serve read-only NetworkCheck configuration.")
    parser.add_argument("--config", type=Path, default=Path("/etc/networkcheck/config.json"))
    parser.add_argument("--state-dir", type=Path, default=Path("/var/lib/networkcheck"))
    parser.add_argument("--bind", default="0.0.0.0", help="IPv4 listen address")
    parser.add_argument("--port", type=int, default=8769)
    args = parser.parse_args()
    with HomeServer((args.bind, args.port), args.config, args.state_dir) as server:
        server.serve_forever()


if __name__ == "__main__":
    main()
