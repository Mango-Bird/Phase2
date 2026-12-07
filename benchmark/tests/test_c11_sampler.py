import importlib.util
import builtins
import re
import math
import types
import unittest
from types import SimpleNamespace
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

    def test_non_finite_prometheus_values_are_preserved_for_summary_accounting(self):
        rows = list(sampler.parse_prometheus(
            'digitalwallet_outbox_worker_up NaN\n'
            'digitalwallet_outbox_worker_up +Inf\n'
            'digitalwallet_outbox_worker_up -Inf\n'))
        self.assertTrue(math.isnan(rows[0][1]))
        self.assertEqual(math.inf, rows[1][1])
        self.assertEqual(-math.inf, rows[2][1])

    def test_disable_actuator_never_builds_or_calls_legacy_source(self):
        original = {
            name: getattr(sampler, name) for name in (
                'sample_system', 'sample_jvm', 'sample_prometheus',
                'sample_mysql_docker', 'sample_docker')
        }
        called = []
        try:
            sampler.sample_system = lambda: iter(())
            sampler.sample_jvm = lambda url: self.fail(f'unexpected Actuator call: {url}')
            sampler.sample_prometheus = lambda url, token: called.append(('prometheus', url)) or iter(())
            sampler.sample_mysql_docker = lambda name: called.append(('mysql', name)) or iter(())
            sampler.sample_docker = lambda names: called.append(('docker', names)) or iter(())
            args = SimpleNamespace(
                disable_actuator=True, actuator_url='http://localhost:8080/actuator',
                prometheus_url='http://127.0.0.1:19091/actuator/prometheus',
                bearer_token_file='token', mysql_container='c11-mysql',
                docker_containers=['c11-app-1'])
            for source in sampler.build_sources(args):
                list(source())
            self.assertEqual(['prometheus', 'mysql', 'docker'], [item[0] for item in called])
        finally:
            for name, value in original.items():
                setattr(sampler, name, value)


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
