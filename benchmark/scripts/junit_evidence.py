#!/usr/bin/env python3
"""Create a deterministic, machine-readable summary from Gradle JUnit XML."""

import argparse
import glob
import json
import os
import sys
import xml.etree.ElementTree as ET
from datetime import datetime, timezone


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument('--results-dir', required=True)
    parser.add_argument('--output', required=True)
    parser.add_argument('--command-exit', required=True, type=int)
    parser.add_argument('--suite', required=True)
    args = parser.parse_args(argv)
    totals = {'tests': 0, 'passed': 0, 'failures': 0, 'errors': 0, 'skipped': 0}
    failed = []
    system_out = {}
    files = sorted(glob.glob(os.path.join(args.results_dir, 'TEST-*.xml')))
    for path in files:
        root = ET.parse(path).getroot()
        for case in root.findall('.//testcase'):
            totals['tests'] += 1
            failure = case.find('failure')
            error = case.find('error')
            skipped = case.find('skipped')
            if failure is not None:
                totals['failures'] += 1
                failed.append({'class': case.get('classname'), 'name': case.get('name'),
                               'type': failure.get('type'), 'message': failure.get('message')})
            elif error is not None:
                totals['errors'] += 1
                failed.append({'class': case.get('classname'), 'name': case.get('name'),
                               'type': error.get('type'), 'message': error.get('message')})
            elif skipped is not None:
                totals['skipped'] += 1
            else:
                totals['passed'] += 1
        output = root.findtext('system-out')
        if output and output.strip():
            # Test stdout contains no credentials by contract. Retain only concise
            # acceptance/result lines, never the entire framework log.
            selected = [line.strip() for line in output.splitlines()
                        if any(token in line for token in (
                            'QA05_', 'outage_seconds=', 'backlog=', 'drain_seconds=',
                            'duplicates=', 'throughput_eps='))]
            if selected:
                system_out[root.get('name', os.path.basename(path))] = selected
    passed = (args.command_exit == 0 and bool(files) and totals['failures'] == 0
              and totals['errors'] == 0 and totals['skipped'] == 0
              and totals['tests'] == totals['passed'])
    result = {
        'generatedAt': datetime.now(timezone.utc).isoformat(),
        'suite': args.suite,
        'commandExitCode': args.command_exit,
        'xmlFiles': len(files),
        'totals': totals,
        'failedTests': failed,
        'acceptanceOutput': system_out,
        'mandatoryPassed': passed,
    }
    with open(args.output, 'w', encoding='utf-8') as target:
        json.dump(result, target, ensure_ascii=False, indent=2)
        target.write('\n')
    return 0 if passed else 2


if __name__ == '__main__':
    sys.exit(main())
