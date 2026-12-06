import importlib.util
import builtins
import re
import types
import unittest
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[2]
SAMPLER_PATH = REPO_ROOT / 'digitalwallet-stress-test' / 'monitor' / 'sampler.py'
SPEC = importlib.util.spec_from_file_location('c11_sampler', SAMPLER_PATH)
sampler = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(sampler)


class PrometheusSamplerTests(unittest.TestCase):
    def test_missing_psutil_allows_import_but_runtime_fails_clearly(self):
        source = SAMPLER_PATH.read_text(encoding='utf-8')
        original_import = builtins.__import__

        def import_without_psutil(name, *args, **kwargs):
            if name == 'psutil':
                raise ImportError('simulated missing psutil')
            return original_import(name, *args, **kwargs)

        module = types.ModuleType('sampler_without_psutil')
        module.__dict__['__builtins__'] = dict(
            vars(builtins), __import__=import_without_psutil)
        exec(compile(source, str(SAMPLER_PATH), 'exec'), module.__dict__)
        self.assertIsNone(module.psutil)
        with self.assertRaisesRegex(SystemExit, 'runtime requires psutil'):
            module.main()

    def test_keeps_reviewed_metrics_and_bounded_labels(self):
        text = (
            '# HELP digitalwallet_outbox_events Current rows\n'
            'digitalwallet_outbox_events{status="pending",event_id="secret-id"} 7\n'
            'hikaricp_connections_active{pool="HikariPool-1"} 3\n'
            'unreviewed_high_cardinality_metric{user_id="42"} 99\n'
        )
        rows = list(sampler.parse_prometheus(text))
        self.assertEqual([
            ('digitalwallet_outbox_events', 7.0, {'status': 'pending'}),
            ('hikaricp_connections_active', 3.0, {'pool': 'HikariPool-1'}),
        ], rows)

    def test_non_numeric_and_comments_are_ignored(self):
        rows = list(sampler.parse_prometheus(
            '# TYPE digitalwallet_outbox_worker_up gauge\n'
            'digitalwallet_outbox_worker_up nope\n'
            'digitalwallet_outbox_worker_up 1\n'))
        self.assertEqual([('digitalwallet_outbox_worker_up', 1.0, {})], rows)


class K6Phase2CompatibilityTests(unittest.TestCase):
    def test_account_state_argument_cannot_be_reused_as_idempotency_key(self):
        source = (REPO_ROOT / 'digitalwallet-stress-test' / 'k6' / 'lib' / 'api.js').read_text(
            encoding='utf-8')
        for operation in ('topUp', 'transfer', 'withdraw'):
            self.assertRegex(source, re.compile(
                rf'{operation}\(token, payload, expected = \[200\], state, '
                r'idempotencyKey = newPaymentKey\(\)\)'))
        self.assertIn("state, idempotencyKey", source)


if __name__ == '__main__':
    unittest.main()
