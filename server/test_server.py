import http.client
import importlib.util
import json
import sqlite3
import tempfile
import unittest
import uuid
from contextlib import closing, contextmanager
from pathlib import Path
from threading import Thread


ROOT = Path(__file__).parent
spec = importlib.util.spec_from_file_location("server", ROOT / "networkcheck-server.py")
server = importlib.util.module_from_spec(spec)
spec.loader.exec_module(server)


class HomeConfigurationTest(unittest.TestCase):
    def test_read_only_endpoint_serves_the_latest_file(self):
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / "config.json"
            original = (ROOT / "config.example.json").read_bytes()
            config.write_bytes(original)
            with server.HomeServer(("127.0.0.1", 0), config, Path(directory) / "state") as httpd:
                worker = Thread(target=httpd.serve_forever)
                worker.start()
                try:
                    port = httpd.server_address[1]
                    self.assertEqual(self.request(port, "GET", "/config.json"), (200, original))
                    self.assertEqual(self.request(port, "GET", "/other.json")[0], 404)
                    self.assertEqual(self.request(port, "PUT", "/config.json")[0], 501)
                    self.assertEqual(config.read_bytes(), original)
                    updated = json.dumps({"version": 1, "dnsName": "example.org", "services": []}).encode()
                    replacement = config.with_suffix(".tmp")
                    replacement.write_bytes(updated)
                    replacement.replace(config)
                    self.assertEqual(self.request(port, "GET", "/config.json"), (200, updated))
                    self.assertEqual(self.request(port, "HEAD", "/config.json"), (200, b""))
                    config.write_text('{"version": 2}', encoding="utf-8")
                    self.assertEqual(self.request(port, "GET", "/config.json")[0], 503)
                    config.write_bytes(b" " * (server.MAX_CONFIG_BYTES + 1))
                    self.assertEqual(self.request(port, "GET", "/config.json")[0], 503)
                finally:
                    httpd.shutdown()
                    worker.join()

    def test_results_are_idempotent_and_bound_to_the_server_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / "config.json"
            config.write_bytes((ROOT / "config.example.json").read_bytes())
            checks = dict.fromkeys(server.CHECKS, "pass")
            report = {"id": str(uuid.uuid4()), "ssid": "Example Wi-Fi", "checkedAt": 1234, "checks": checks}
            with self.serve(config) as httpd:
                port = httpd.server_address[1]
                identity = httpd.server_id
                batch = {"version": 1, "serverId": identity, "reports": [report]}
                self.assertEqual(self.request(port, "POST", "/results", batch)[0], 204)
                self.assertEqual(self.request(port, "POST", "/results", batch)[0], 204)
                self.assertEqual(self.request(port, "POST", "/results", batch | {"serverId": "other"})[0], 400)
                checks["dns"] = "running"
                self.assertEqual(self.request(port, "POST", "/results", batch)[0], 400)
                with closing(sqlite3.connect(httpd.database)) as db:
                    self.assertEqual(db.execute("SELECT id, ssid, checked_at FROM results").fetchall(),
                                     [(report["id"], "Example Wi-Fi", 1234)])
            with self.serve(config) as restarted:
                self.assertEqual(restarted.server_id, identity)

    def test_recent_results_include_all_clients_and_omit_identifiers(self):
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / "config.json"
            config.write_bytes((ROOT / "config.example.json").read_bytes())
            checks = dict.fromkeys(server.CHECKS, "pass")
            with self.serve(config) as httpd:
                port = httpd.server_address[1]
                status, body = self.request(port, "GET", "/results")
                self.assertEqual((status, json.loads(body)), (200, {"version": 1, "reports": []}))
                for ssid, times in (("Example Wi-Fi", range(10, 25)), ("Guest Wi-Fi", range(1, 10))):
                    reports = [{"id": str(uuid.uuid4()), "ssid": ssid, "checkedAt": time, "checks": checks}
                               for time in times]
                    batch = {"version": 1, "serverId": httpd.server_id, "reports": reports}
                    self.assertEqual(self.request(port, "POST", "/results", batch)[0], 204)
                status, body = self.request(port, "GET", "/results")
                self.assertEqual(status, 200)
                expected = [{"checkedAt": time, "checks": checks} for time in range(24, 4, -1)]
                self.assertEqual(json.loads(body), {"version": 1, "reports": expected})
                self.assertEqual(self.request(port, "HEAD", "/results"), (200, b""))

    def test_diagnostics_survive_migration_and_retries(self):
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / "config.json"
            config.write_bytes((ROOT / "config.example.json").read_bytes())
            state = Path(directory) / "state"
            state.mkdir()
            checks = dict.fromkeys(server.CHECKS, "pass")
            with closing(sqlite3.connect(state / "results.db")) as db, db:
                db.execute("CREATE TABLE results (id TEXT UNIQUE NOT NULL, ssid TEXT NOT NULL, "
                           "checked_at INTEGER NOT NULL, checks TEXT NOT NULL)")
                db.execute("INSERT INTO results VALUES (?, ?, ?, ?)",
                           (str(uuid.uuid4()), "Example Wi-Fi", 100, json.dumps(checks)))
            with self.serve(config) as httpd:
                port = httpd.server_address[1]
                report = {"id": str(uuid.uuid4()), "ssid": "Example Wi-Fi", "checkedAt": 200,
                          "checks": checks, "diagnostic": "Gateway: connected · 2 ms"}
                batch = {"version": 1, "serverId": httpd.server_id, "reports": [report]}
                self.assertEqual(self.request(port, "POST", "/results", batch)[0], 204)
                self.assertEqual(self.request(port, "POST", "/results", batch)[0], 204)
                status, body = self.request(port, "GET", "/results", headers={"X-NetworkCheck-Diagnostics": "1"})
                self.assertEqual(status, 200)
                self.assertEqual(json.loads(body)["reports"], [
                    {"checkedAt": 200, "checks": checks, "diagnostic": report["diagnostic"]},
                    {"checkedAt": 100, "checks": checks},
                ])
                _, legacy_body = self.request(port, "GET", "/results")
                self.assertNotIn("diagnostic", json.loads(legacy_body)["reports"][0])
                report["diagnostic"] = "x" * (server.MAX_DIAGNOSTIC_LENGTH + 1)
                self.assertEqual(self.request(port, "POST", "/results", batch)[0], 400)

    @contextmanager
    def serve(self, config):
        with server.HomeServer(("127.0.0.1", 0), config, config.parent / "state") as httpd:
            worker = Thread(target=httpd.serve_forever)
            worker.start()
            try:
                yield httpd
            finally:
                httpd.shutdown()
                worker.join()

    def request(self, port, method, path, body=None, headers=None):
        connection = http.client.HTTPConnection("127.0.0.1", port, timeout=2)
        try:
            if body is None:
                connection.request(method, path, headers=headers or {})
            else:
                connection.request(method, path, json.dumps(body), {"Content-Type": "application/json"})
            response = connection.getresponse()
            if response.status == 200:
                self.assertEqual(response.getheader("Content-Type"), "application/json")
                self.assertEqual(response.getheader("Cache-Control"), "no-store")
                self.assertIsNotNone(response.getheader("X-NetworkCheck-Server-Id"))
            return response.status, response.read()
        finally:
            connection.close()


if __name__ == "__main__":
    unittest.main()
