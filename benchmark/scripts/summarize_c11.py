#!/usr/bin/env python3
"""Apply Phase 2 outbox/inbox/C10 gates after the shared C00 evidence gates."""

import argparse
import json
import os
import sys

import summarize_run


def read_sections(path):
    sections = {}
    with open(path, encoding='utf-8-sig') as source:
        lines = [line.rstrip('\r\n').split('\t') for line in source if line.strip()]
    for index, row in enumerate(lines):
        if row and row[0] in {'wallets', 'transaction_outbox', 'outbox_status', 'inbox'}:
            if index == 0:
                continue
            header = lines[index - 1]
            if header and header[0] == 'check_name' and len(header) == len(row):
                sections[row[0]] = dict(zip(header[1:], row[1:]))
    return sections


def latest_json_record(path, required_key):
    result = None
    with open(path, encoding='utf-8-sig') as source:
        for line in source:
            line = line.strip()
            if not line.startswith('{'):
                continue
            try:
                candidate = json.loads(line)
            except json.JSONDecodeError:
                continue
            if required_key in candidate:
                result = candidate
    return result


def integer(section, key, errors):
    try:
        value = section[key]
        if value == 'NULL':
            raise ValueError('SQL NULL is not a verified zero')
        return int(value)
    except (KeyError, TypeError, ValueError):
        errors.append(f'invalid or missing Phase 2 value: {key}')
        return None


def phase2_gate(run_dir):
    errors = []
    try:
        sections = read_sections(os.path.join(run_dir, 'phase2-verification.tsv'))
    except OSError as error:
        sections = {}
        errors.append(f'cannot read phase2-verification.tsv: {error}')
    required = {'wallets', 'transaction_outbox', 'outbox_status', 'inbox'}
    missing = sorted(required - sections.keys())
    if missing:
        errors.append(f'missing Phase 2 verification sections: {", ".join(missing)}')

    wallets = sections.get('wallets', {})
    outbox = sections.get('transaction_outbox', {})
    status = sections.get('outbox_status', {})
    inbox = sections.get('inbox', {})
    values = {
        'walletFailureCount': integer(wallets, 'failure_count', errors),
        'negativeBalanceCount': integer(wallets, 'negative_count', errors),
        'transactionCount': integer(outbox, 'transaction_count', errors),
        'eventCount': integer(outbox, 'event_count', errors),
        'missingEventCount': integer(outbox, 'missing_event_count', errors),
        'orphanEventCount': integer(outbox, 'orphan_event_count', errors),
        'pendingCount': integer(status, 'pending_count', errors),
        'claimedCount': integer(status, 'claimed_count', errors),
        'doneCount': integer(status, 'done_count', errors),
        'deadCount': integer(status, 'dead_count', errors),
        'inboxCount': integer(inbox, 'inbox_count', errors),
        'duplicateInboxCount': integer(inbox, 'duplicate_count', errors),
    }

    try:
        reconciliation = latest_json_record(
            os.path.join(run_dir, 'reconciliation-command.log'), 'runId')
    except OSError as error:
        reconciliation = None
        errors.append(f'cannot read reconciliation-command.log: {error}')
    if reconciliation is None:
        errors.append('missing C10 reconciliation JSON result')

    checks = {
        'walletLedgerMatches': values['walletFailureCount'] == 0,
        'noNegativeBalances': values['negativeBalanceCount'] == 0,
        'oneOutboxEventPerTransaction': (
            values['transactionCount'] is not None
            and values['transactionCount'] == values['eventCount']
            and values['missingEventCount'] == 0 and values['orphanEventCount'] == 0),
        'outboxDrainedWithoutDead': (
            values['pendingCount'] == 0 and values['claimedCount'] == 0
            and values['deadCount'] == 0
            and values['doneCount'] is not None
            and values['eventCount'] is not None
            and values['doneCount'] == values['eventCount']),
        'noDuplicateInboxDelivery': values['duplicateInboxCount'] == 0,
        'c10CompletedWithoutFindings': bool(
            reconciliation and reconciliation.get('status') == 'COMPLETED'
            and reconciliation.get('findingCount') == 0
            and reconciliation.get('insufficientCount') == 0),
    }
    for name, passed in checks.items():
        if not passed:
            errors.append(f'Phase 2 mandatory check failed: {name}')
    return {
        'values': values,
        'reconciliation': reconciliation,
        'checks': checks,
        'mandatoryPassed': not errors and all(checks.values()),
        'errors': errors,
    }


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument('--run-dir', required=True)
    parser.add_argument('--k6-exit', required=True, type=int)
    parser.add_argument('--profile', required=True, choices=('smoke', 'load', 'hot-wallet'))
    parser.add_argument('--repo-root', required=True)
    parser.add_argument('--additional-wallets', default=0, type=int)
    parser.add_argument('--harness-manifest')
    args = parser.parse_args(argv)
    shared_exit = summarize_run.main([
        '--run-dir', args.run_dir, '--k6-exit', str(args.k6_exit),
        '--profile', args.profile, '--repo-root', args.repo_root,
        '--additional-wallets', str(args.additional_wallets),
    ])
    report_path = os.path.join(args.run_dir, 'run-summary.json')
    with open(report_path, encoding='utf-8') as source:
        report = json.load(source)
    phase2 = phase2_gate(args.run_dir)
    harness = None
    harness_errors = []
    if args.harness_manifest:
        try:
            with open(args.harness_manifest, encoding='utf-8-sig') as source:
                harness = json.load(source)
            if not isinstance(harness, dict):
                raise ValueError('manifest root is not an object')
            harness_errors.extend(str(value) for value in harness.get('failures', []))
            harness_errors.extend(
                str(value) for value in harness.get('evidenceCollectionErrors', []))
            if harness.get('drain', {}).get('status') != 'PASSED':
                harness_errors.append('outbox drain did not pass the 120-second gate')
        except (OSError, json.JSONDecodeError, TypeError, ValueError) as error:
            harness_errors.append(f'cannot read harness manifest: {error}')
    report['phase2Verification'] = phase2
    report['harnessEvidence'] = harness
    report['gate']['sharedC00Passed'] = shared_exit == 0
    report['gate']['phase2Passed'] = phase2['mandatoryPassed']
    report['gate']['harnessPassed'] = not harness_errors
    report['gate']['mandatoryPassed'] = (
        shared_exit == 0 and phase2['mandatoryPassed'] and not harness_errors)
    report['completenessErrors'].extend(phase2['errors'])
    report['completenessErrors'].extend(harness_errors)
    with open(report_path, 'w', encoding='utf-8') as target:
        json.dump(report, target, ensure_ascii=False, indent=2, allow_nan=False)
        target.write('\n')
    return 0 if report['gate']['mandatoryPassed'] else 2


if __name__ == '__main__':
    sys.exit(main())
