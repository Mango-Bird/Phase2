# C12-B Release and rollback checklist for C12-A

**Decision owner: A. Current recommendation: NO-GO.** C12-B does not approve a release.

## GO/NO-GO checklist

- [ ] Record exact target SHA and image digest/source fingerprint.
- [ ] Every required contract is ACCEPTED by its owner/reviewer; PROPOSED is not equivalent.
- [ ] Required `Backend build and test` is SUCCESS on that exact SHA.
- [ ] Migration preflight/history/checksums match a supported path; backup checksum and restore test
      are recorded; `baselineOnMigrate=false`, `outOfOrder=false`, `ddl-auto=validate`.
- [ ] Secret scan/config review: unique JWT secret, protected DB credentials, private management
      listener, one approved worker-enabled instance.
- [ ] Deployment smoke, readiness, worker health, Payment/idempotency/history/inbox pass.
- [ ] QA01–QA10 evidence targets the integrated release configuration.
- [ ] QA05/QA06 recovery evidence and QA09 reconciliation evidence remain applicable.
- [ ] Known limitations and escalation owners are accepted.
- [ ] **QA08 passes or A records an explicit contract-compliant disposition of C11-PERF-01.**

Current matrix: QA01 PASS, QA02 PASS, QA03 PASS, QA04 PASS, QA05 PASS (retained combined-run failure
also documented), QA06 PASS, QA07 PASS, **QA08 FAIL**, QA09 PASS, QA10 PASS. Therefore release is
NO-GO while `C11-PERF-01` is open.

## Decision points

- Application binary rollback: use the prior verified image only if it is schema-compatible. Keep
  database and durable outbox/inbox; re-run smoke and reconciliation.
- Schema: there are no down migrations. Prefer reviewed roll-forward. Never edit Flyway history or
  assume an older binary understands a newer schema.
- Database restore: use only for an approved data/schema recovery point after writers are stopped.
  Validate backup SHA, restore to a new target first, account for all commits after the snapshot and
  obtain incident-owner approval before cutover.
- Data recovery: preserve source, audit trail, outbox/inbox and reconciliation evidence. Do not
  manually adjust wallets or mark events DONE. Escalate money invariants to A/Payment owner,
  migration to C02 owner, worker/replay to C07 owner, observability to C09 owner.

## C12-A handoff

A must decide contract acceptance, QA08 disposition, final release SHA, production backup/restore
owner, production replay adapter limitation, rollout window and rollback authority. C12-B evidence
only proves the isolated verification described in the evidence files.

