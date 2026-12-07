import csv
import importlib.util
import json
import math
import tempfile
import unittest
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[2]


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


summarize_run = load_module(
    'c11_review_summarize_run', REPO_ROOT / 'benchmark/scripts/summarize_run.py')
aggregate_c11 = load_module(
    'c11_review_aggregate', REPO_ROOT / 'benchmark/scripts/aggregate_c11.py')
junit_evidence = load_module(
    'c11_review_junit', REPO_ROOT / 'benchmark/scripts/junit_evidence.py')


class ResourceSummaryTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)

    def tearDown(self):
        self.temp.cleanup()

    def write_samples(self, values):
        with (self.root / 'sampler.csv').open('w', newline='', encoding='utf-8') as target:
            writer = csv.writer(target)
            writer.writerow(['timestamp', 'category', 'metric', 'value', 'unit', 'labels'])
            for index, value in enumerate(values):
                writer.writerow([index, 'prometheus', 'digitalwallet_outbox_events',
                                 value, '', '{}'])

    def test_mixed_finite_nan_and_infinities_excludes_non_finite(self):
        self.write_samples(['NaN', 'Infinity', '-Infinity', '1', '3'])
        item = summarize_run.resource_summary(self.root)[
            'prometheus.digitalwallet_outbox_events.host']
        self.assertEqual({'min': 1.0, 'avg': 2.0, 'max': 3.0, 'samples': 2,
                          'nonFiniteSamples': 3, 'observedSamples': 5}, item)
        json.dumps(item, allow_nan=False)

    def test_all_non_finite_is_null_not_zero(self):
        self.write_samples(['NaN', 'Infinity', '-Infinity'])
        item = summarize_run.resource_summary(self.root)[
            'prometheus.digitalwallet_outbox_events.host']
        self.assertIsNone(item['min'])
        self.assertIsNone(item['avg'])
        self.assertIsNone(item['max'])
        self.assertEqual(0, item['samples'])
        self.assertEqual(3, item['nonFiniteSamples'])

    def test_no_samples_is_distinct_from_real_zero(self):
        self.write_samples([])
        self.assertEqual({}, summarize_run.resource_summary(self.root))
        self.write_samples(['0'])
        item = summarize_run.resource_summary(self.root)[
            'prometheus.digitalwallet_outbox_events.host']
        self.assertEqual(0.0, item['avg'])
        self.assertEqual(1, item['samples'])


class StrictAggregateTests(unittest.TestCase):
    def test_aggregate_reads_corrected_strict_summaries(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            for name in (*aggregate_c11.LOAD_RUNS, aggregate_c11.HOT_RUN):
                directory = root / name
                directory.mkdir()
                (directory / 'run-summary.json').write_text(json.dumps({
                    'requests': 10, 'achievedRps': 95.0,
                    'latencyMs': {'p50': 10.0, 'p95': 100.0, 'p99': 200.0},
                    'httpFailedRate': 0.0, 'unexpectedFailures': 0,
                    'droppedIterations': None, 'rawMetrics': {'sha256': 'a' * 64},
                    'resources': {'metric': {'avg': None, 'nonFiniteSamples': 2}},
                    'gate': {'mandatoryPassed': True},
                }, allow_nan=False), encoding='utf-8')
            baseline = root / 'baseline.json'
            baseline.write_text(json.dumps({'statistics': {
                'achievedRps': {'median': 100.0}, 'p50Ms': {'median': 10.0},
                'p95Ms': {'median': 100.0}, 'p99Ms': {'median': 200.0}}}), encoding='utf-8')
            output = root / 'aggregate.json'
            self.assertEqual(0, aggregate_c11.main([
                '--evidence-root', str(root), '--baseline', str(baseline),
                '--output', str(output)]))
            json.loads(output.read_text(encoding='utf-8'),
                       parse_constant=lambda value: self.fail(value))


class JunitIsolationTests(unittest.TestCase):
    @staticmethod
    def xml(suite, failed=False):
        failure = '<failure type="AssertionError" message="boom" />' if failed else ''
        return (f'<testsuite name="{suite}" tests="1" failures="{int(failed)}" '
                f'errors="0" skipped="0"><testcase classname="{suite}" name="case">'
                f'{failure}</testcase></testsuite>')

    def test_stale_unexpected_xml_fails_targeted_evidence(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / 'TEST-Expected.xml').write_text(self.xml('Expected'), encoding='utf-8')
            (root / 'TEST-Stale.xml').write_text(self.xml('Stale'), encoding='utf-8')
            output = root / 'summary.json'
            exit_code = junit_evidence.main([
                '--results-dir', str(root), '--output', str(output), '--command-exit', '0',
                '--suite', 'targeted', '--expected-suite', 'Expected'])
            self.assertEqual(2, exit_code)
            report = json.loads(output.read_text(encoding='utf-8'))
            self.assertIn('unexpected JUnit suite: Stale', report['evidenceCollectionErrors'])

    def test_failure_still_writes_machine_readable_summary(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / 'TEST-Expected.xml').write_text(
                self.xml('Expected', failed=True), encoding='utf-8')
            output = root / 'summary.json'
            self.assertEqual(2, junit_evidence.main([
                '--results-dir', str(root), '--output', str(output), '--command-exit', '1',
                '--suite', 'targeted', '--expected-suite', 'Expected']))
            report = json.loads(output.read_text(encoding='utf-8'))
            self.assertEqual(1, report['totals']['failures'])
            self.assertFalse(report['mandatoryPassed'])


class PowerShellHarnessContractTests(unittest.TestCase):
    def test_drain_timeout_is_caught_before_independent_evidence_steps(self):
        source = (REPO_ROOT / 'benchmark/c11/run-c11.ps1').read_text(encoding='utf-8')
        wait = source.index('Wait-OutboxDrain 120')
        reconcile = source.index("Invoke-EvidenceStep 'reconciliation command'", wait)
        summarize = source.index("Invoke-EvidenceStep 'summary generation'", reconcile)
        final_throw = source.index('throw $script:runFailures[0]', summarize)
        self.assertLess(wait, reconcile)
        self.assertLess(reconcile, summarize)
        self.assertLess(summarize, final_throw)
        self.assertIn("drainStatus = 'FAILED'", source)
        self.assertIn("'manifest.json'", source)

    def test_failure_campaign_cleans_targeted_reports_and_writes_manifest_in_catch(self):
        source = (REPO_ROOT / 'benchmark/c11/run-failure-campaign.ps1').read_text(
            encoding='utf-8')
        self.assertLess(source.index('cleanTest --no-daemon'),
                        source.index("Save-JunitSummary 'targeted'"))
        catch = source.index('catch {')
        self.assertIn('Write-CampaignManifest', source[catch:])


if __name__ == '__main__':
    unittest.main()
