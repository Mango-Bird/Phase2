import importlib.util
import json
import sys
import tempfile
import unittest
from unittest import mock
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / 'benchmark' / 'scripts' / 'summarize_c11.py'
sys.path.insert(0, str(SCRIPT.parent))
SPEC = importlib.util.spec_from_file_location('summarize_c11', SCRIPT)
summarize_c11 = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(summarize_c11)


VALID_TSV = """check_name\ttotal_count\tfailure_count\tnegative_count
wallets\t16\t0\t0
check_name\ttransaction_count\tevent_count\tmissing_event_count\torphan_event_count
transaction_outbox\t14\t14\t0\t0
check_name\tpending_count\tclaimed_count\tdone_count\tdead_count\ttotal_count
outbox_status\t0\t0\t14\t0\t14
check_name\tinbox_count\tduplicate_count
inbox\t20\t0
"""


class Phase2GateTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.run_dir = Path(self.temp.name)
        (self.run_dir / 'phase2-verification.tsv').write_text(VALID_TSV, encoding='utf-8')
        report = {
            'runId': '00000000-0000-0000-0000-000000000001',
            'status': 'COMPLETED', 'findingCount': 0, 'insufficientCount': 0,
        }
        (self.run_dir / 'reconciliation-command.log').write_text(
            'safe log line\n' + json.dumps(report) + '\n', encoding='utf-8')

    def tearDown(self):
        self.temp.cleanup()

    def test_complete_phase2_evidence_passes(self):
        gate = summarize_c11.phase2_gate(self.run_dir)
        self.assertTrue(gate['mandatoryPassed'])
        self.assertEqual(14, gate['values']['eventCount'])
        self.assertEqual(20, gate['values']['inboxCount'])

    def test_dead_or_duplicate_delivery_cannot_pass(self):
        broken = VALID_TSV.replace('outbox_status\t0\t0\t14\t0\t14',
                                   'outbox_status\t0\t0\t13\t1\t14').replace(
                                       'inbox\t20\t0', 'inbox\t20\t1')
        (self.run_dir / 'phase2-verification.tsv').write_text(broken, encoding='utf-8')
        gate = summarize_c11.phase2_gate(self.run_dir)
        self.assertFalse(gate['mandatoryPassed'])
        self.assertIn('Phase 2 mandatory check failed: outboxDrainedWithoutDead', gate['errors'])
        self.assertIn('Phase 2 mandatory check failed: noDuplicateInboxDelivery', gate['errors'])

    def test_empty_outbox_is_verified_as_zero(self):
        empty = VALID_TSV.replace('transaction_outbox\t14\t14\t0\t0',
                                  'transaction_outbox\t0\t0\t0\t0').replace(
                                      'outbox_status\t0\t0\t14\t0\t14',
                                      'outbox_status\t0\t0\t0\t0\t0')
        (self.run_dir / 'phase2-verification.tsv').write_text(empty, encoding='utf-8')
        self.assertTrue(summarize_c11.phase2_gate(self.run_dir)['mandatoryPassed'])

    def test_pending_events_cannot_pass(self):
        broken = VALID_TSV.replace('outbox_status\t0\t0\t14\t0\t14',
                                   'outbox_status\t1\t0\t13\t0\t14')
        (self.run_dir / 'phase2-verification.tsv').write_text(broken, encoding='utf-8')
        self.assertFalse(summarize_c11.phase2_gate(self.run_dir)['mandatoryPassed'])

    def test_done_count_must_equal_event_count(self):
        broken = VALID_TSV.replace('outbox_status\t0\t0\t14\t0\t14',
                                   'outbox_status\t0\t0\t13\t0\t13')
        (self.run_dir / 'phase2-verification.tsv').write_text(broken, encoding='utf-8')
        gate = summarize_c11.phase2_gate(self.run_dir)
        self.assertFalse(gate['mandatoryPassed'])
        self.assertIn('Phase 2 mandatory check failed: outboxDrainedWithoutDead', gate['errors'])

    def test_sql_null_is_not_coerced_to_zero(self):
        broken = VALID_TSV.replace('outbox_status\t0\t0\t14\t0\t14',
                                   'outbox_status\tNULL\t0\t14\t0\t14')
        (self.run_dir / 'phase2-verification.tsv').write_text(broken, encoding='utf-8')
        gate = summarize_c11.phase2_gate(self.run_dir)
        self.assertFalse(gate['mandatoryPassed'])
        self.assertTrue(any('pending_count' in error for error in gate['errors']))

    def test_malformed_output_and_query_failure_cannot_pass(self):
        (self.run_dir / 'phase2-verification.tsv').write_text('not\ta\tsection\n', encoding='utf-8')
        self.assertFalse(summarize_c11.phase2_gate(self.run_dir)['mandatoryPassed'])
        (self.run_dir / 'phase2-verification.tsv').unlink()
        gate = summarize_c11.phase2_gate(self.run_dir)
        self.assertFalse(gate['mandatoryPassed'])
        self.assertTrue(any('cannot read' in error for error in gate['errors']))

    def test_failed_drain_manifest_forces_detailed_nonzero_summary(self):
        report_path = self.run_dir / 'run-summary.json'
        report_path.write_text(json.dumps({
            'gate': {}, 'completenessErrors': []
        }), encoding='utf-8')
        manifest = self.run_dir / 'manifest.json'
        manifest.write_text(json.dumps({
            'drain': {'status': 'FAILED', 'timeoutSeconds': 120,
                      'durationMilliseconds': 120001, 'reason': 'timeout'},
            'failures': ['Outbox did not drain within 120 seconds'],
            'evidenceCollectionErrors': []
        }), encoding='utf-8')
        with mock.patch.object(summarize_c11.summarize_run, 'main', return_value=0):
            exit_code = summarize_c11.main([
                '--run-dir', str(self.run_dir), '--k6-exit', '0', '--profile', 'smoke',
                '--repo-root', str(REPO_ROOT), '--harness-manifest', str(manifest)])
        self.assertEqual(2, exit_code)
        report = json.loads(report_path.read_text(encoding='utf-8'))
        self.assertFalse(report['gate']['mandatoryPassed'])
        self.assertEqual('FAILED', report['harnessEvidence']['drain']['status'])
        self.assertTrue(any('120-second' in error for error in report['completenessErrors']))

    def test_reconciliation_findings_cannot_pass(self):
        (self.run_dir / 'reconciliation-command.log').write_text(json.dumps({
            'runId': 'x', 'status': 'COMPLETED', 'findingCount': 1,
            'insufficientCount': 0,
        }), encoding='utf-8')
        gate = summarize_c11.phase2_gate(self.run_dir)
        self.assertFalse(gate['mandatoryPassed'])
        self.assertIn('Phase 2 mandatory check failed: c10CompletedWithoutFindings', gate['errors'])


if __name__ == '__main__':
    unittest.main()
