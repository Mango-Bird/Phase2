import importlib.util
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / 'benchmark' / 'c11' / 'private_transfer_server.py'
SPEC = importlib.util.spec_from_file_location('private_transfer_server', SCRIPT)
transfer = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(transfer)


class PrivateTransferServerTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        root = Path(self.temp.name)
        for run in transfer.RUNS:
            directory = root / run
            directory.mkdir()
            (directory / 'k6_raw.csv').write_bytes(f'{run}\n'.encode())
        self.token = 't' * 48
        self.server = ThreadingHTTPServer(
            ('127.0.0.1', 0), transfer.handler(root, self.token))
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.base = f'http://127.0.0.1:{self.server.server_port}'

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.temp.cleanup()

    def request(self, path, token=None):
        request = urllib.request.Request(self.base + path)
        if token is not None:
            request.add_header('Authorization', f'Bearer {token}')
        return urllib.request.urlopen(request, timeout=2)

    def test_rejects_missing_or_invalid_bearer_token(self):
        for token in (None, 'wrong'):
            with self.assertRaises(urllib.error.HTTPError) as failure:
                self.request('/load-run-01', token)
            self.assertEqual(401, failure.exception.code)
            failure.exception.close()

    def test_serves_only_the_four_bounded_raw_objects(self):
        with self.request('/load-run-01', self.token) as response:
            self.assertEqual(b'load-run-01\n', response.read())
            self.assertEqual('no-store', response.headers['Cache-Control'])
        for path in ('/', '/load-run-01/', '/../metadata.json', '/unknown'):
            with self.assertRaises(urllib.error.HTTPError) as failure:
                self.request(path, self.token)
            self.assertEqual(404, failure.exception.code)
            failure.exception.close()


if __name__ == '__main__':
    unittest.main()
