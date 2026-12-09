# C12-B handoff summary

C12-B is **PROPOSED / READY FOR A REVIEW**, not ACCEPTED. Start with:

- Contract and acceptance matrix: `contracts/C12-B-r1.md`
- Executable operations runbook: `runbooks/c12-b-operations-handoff.md`
- Existing detailed migration/reconciliation runbooks: `runbooks/c02-b-database-migration.md` and
  `runbooks/c10-b-reconciliation.md`
- Release/rollback checklist: `runbooks/c12-b-release-rollback-checklist.md`
- Human/machine evidence: `evidence/c12-b-operations-handoff-r1.md` and
  `evidence/c12-b-operational-verification-r1.json`
- PR #20 review fixes: `evidence/c12-b-review-fixes-r1.md`, failed attempt
  `evidence/c12-b-operational-verification-r2.json`, and final PASS
  `evidence/c12-b-operational-verification-r3.json` (PowerShell 5.1) plus
  `evidence/c12-b-operational-verification-r4.json` (PowerShell 7.7)
- Reproducible isolated harness: `../../operations/c12/README.md`

Verified: clean deployment, strict migrations, business-flow seed, worker recovery, consistent
backup, isolated restore, before/after data equality, post-restore smoke and idempotency,
reconciliation healthy/discrepancy cases, management checks and real-MySQL DEAD replay gate.

C12-A remains **NO-GO**: official C11 QA08 is FAIL (`+415.478%` median p95 delta) and
`C11-PERF-01` is open. A must also decide how to handle the missing production CLI/HTTP adapter for
authorized DEAD replay. Nothing in this handoff changes benchmark evidence or accepts a contract.
