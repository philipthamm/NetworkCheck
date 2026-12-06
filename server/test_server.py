import http.client
import importlib.util
import json
import tempfile
import unittest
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
            with server.ThreadingHTTPServer(("127.0.0.1", 0), server.ConfigHandler) as httpd:
                httpd.config = config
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

    def request(self, port, method, path):
        connection = http.client.HTTPConnection("127.0.0.1", port, timeout=2)
        try:
            connection.request(method, path)
            response = connection.getresponse()
            if response.status == 200:
                self.assertEqual(response.getheader("Content-Type"), "application/json")
                self.assertEqual(response.getheader("Cache-Control"), "no-store")
            return response.status, response.read()
        finally:
            connection.close()


if __name__ == "__main__":
    unittest.main()
