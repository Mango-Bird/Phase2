#!/usr/bin/env python3
"""Aggregate the locked C11 campaign and assess the locked QA08 budget."""

import argparse
import json
import math
import os
import statistics
import sys
from datetime import datetime, timezone


LOAD_RUNS = ('load-run-01', 'load-run-02', 'load-run-03')
HOT_RUN = 'hot-wallet-run-01'


def read_json(path):
    with open(path, encoding='utf-8') as source:
        return json.load(source)


def percent_change(current, baseline):
    if (not isinstance(current, (int, float)) or not math.isfinite(current)
            or not isinstance(baseline, (int, float)) or not math.isfinite(baseline)
            or baseline == 0):
        return None
    return (current - baseline) * 100.0 / baseline


def stats(values):
    return {
        'min': min(values), 'median': statistics.median(values),
        'max': max(values), 'mean': statistics.mean(values),
        'coefficientOfVariation': (
            statistics.pstdev(values) / statistics.mean(values)
            if statistics.mean(values) else 0.0),
    }


def compact(run):
    return {
        'requests': run.get('requests'),
        'achievedRps': run.get('achievedRps'),
        'p50Ms': run.get('latencyMs', {}).get('p50'),
        'p95Ms': run.get('latencyMs', {}).get('p95'),
        'p99Ms': run.get('latencyMs', {}).get('p99'),
        'httpFailedRate': run.get('httpFailedRate'),
        'unexpectedFailures': run.get('unexpectedFailures'),
        'droppedIterations': run.get('droppedIterations'),
        'rawSha256': run.get('rawMetrics', {}).get('sha256'),
        'mandatoryPassed': run.get('gate', {}).get('mandatoryPassed') is True,
    }


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument('--evidence-root', required=True)
    parser.add_argument('--baseline', required=True)
    parser.add_argument('--output', required=True)
    args = parser.parse_args(argv)
    errors = []
    runs = []
    for name in LOAD_RUNS:
        try:
            report = read_json(os.path.join(args.evidence_root, name, 'run-summary.json'))
        except (OSError, json.JSONDecodeError) as error:
            errors.append(f'{name}: cannot read run summary: {error}')
            continue
        item = compact(report)
        item['name'] = name
        runs.append(item)
        if not item['mandatoryPassed']:
            errors.append(f'{name}: mandatory evidence gate is not PASS')
    try:
        hot = compact(read_json(os.path.join(args.evidence_root, HOT_RUN, 'run-summary.json')))
    except (OSError, json.JSONDecodeError) as error:
        hot = None
        errors.append(f'{HOT_RUN}: cannot read run summary: {error}')
    if hot and not hot['mandatoryPassed']:
        errors.append(f'{HOT_RUN}: mandatory evidence gate is not PASS')

    baseline = read_json(args.baseline)
    baseline_stats = baseline['statistics']
    statistics_result = {}
    for key in ('achievedRps', 'p50Ms', 'p95Ms', 'p99Ms', 'unexpectedFailures'):
        values = [run[key] for run in runs
                  if isinstance(run.get(key), (int, float)) and math.isfinite(run[key])]
        if len(values) != len(LOAD_RUNS):
            errors.append(f'missing numeric {key} in one or more standard runs')
        elif values:
            statistics_result[key] = stats(values)

    final_rps = statistics_result.get('achievedRps', {}).get('median')
    final_p95 = statistics_result.get('p95Ms', {}).get('median')
    baseline_rps = baseline_stats['achievedRps']['median']
    baseline_p95 = baseline_stats['p95Ms']['median']
    comparison = {
        'achievedRpsPercent': percent_change(final_rps, baseline_rps),
        'p50Percent': percent_change(
            statistics_result.get('p50Ms', {}).get('median'),
            baseline_stats['p50Ms']['median']),
        'p95Percent': percent_change(final_p95, baseline_p95),
        'p99Percent': percent_change(
            statistics_result.get('p99Ms', {}).get('median'),
            baseline_stats['p99Ms']['median']),
    }
    qa08 = {
        'throughputNotDownMoreThan10Percent': (
            comparison['achievedRpsPercent'] is not None
            and comparison['achievedRpsPercent'] >= -10.0),
        'p95NotUpMoreThan10Percent': (
            comparison['p95Percent'] is not None and comparison['p95Percent'] <= 10.0),
        'allRunMandatoryGatesPassed': not errors and len(runs) == 3 and hot is not None,
    }
    qa08['passed'] = all(qa08.values())
    result = {
        'generatedAt': datetime.now(timezone.utc).isoformat(),
        'baselineSource': os.path.normpath(args.baseline),
        'baselineMedian': {'achievedRps': baseline_rps, 'p95Ms': baseline_p95},
        'runs': runs,
        'statistics': statistics_result,
        'hotWallet': hot,
        'comparisonPercent': comparison,
        'qa08': qa08,
        'errors': errors,
    }
    os.makedirs(os.path.dirname(os.path.abspath(args.output)), exist_ok=True)
    with open(args.output, 'w', encoding='utf-8') as target:
        json.dump(result, target, ensure_ascii=False, indent=2, allow_nan=False)
        target.write('\n')
    return 0 if qa08['passed'] else 2


if __name__ == '__main__':
    sys.exit(main())
