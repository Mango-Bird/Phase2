# C11-B — C00 baseline verification

Verified read-only on 2026-12-06 (Asia/Saigon). No C00 file was modified, renamed or deleted.

## Raw evidence integrity

| Run | Bytes | Direct SHA-256 | Aggregate SHA-256 | Result |
|---|---:|---|---|---|
| load-run-01 | 304,321,986 | `f9191aa660f5aa61f3ef7061d6854d60fc4088461d7a0be9fe88d1f27a90ff09` | same | PASS |
| load-run-02 | 297,686,915 | `ad1b9d310798c73a9e6df08f9c308241056d0a126c80d86ce6edcb9795abbb02` | same | PASS |
| load-run-03 | 303,663,888 | `bba09c3b0af9adab610d877536a7b34f59317648c04439e2fa80e927d1118ac2` | same | PASS |
| hot-wallet-run-01 | 305,828,098 | `84a4450bec33151d8a01626fdfd6a1e645b8e3b5122e6dd5c6f6e91a24e3c87c` | same | PASS |

The four official raw files total 1,211,500,887 bytes. Additional diagnostic/warm-up raw files were
not substituted into the official aggregate.

## Locked baseline values

Standard medians from `benchmark/evidence/C00-B-redo/aggregate-summary.json`:

- achieved throughput: 92.55233992372415 requests/s;
- p50: 8.503226 ms;
- p95: 357.556328 ms;
- p99: 4,441.3767136 ms;
- unexpected failures: 413;
- wallet reconciliation: complete, zero mismatch, zero negative balance and zero client invariant.

Hot-wallet reference: 91.46686811004868 requests/s, p95 1,807.2751064 ms, p99
4,116.67897396 ms and 14,075 unexpected failures. Those failures are retained as historical facts;
C11 does not rewrite the baseline or require historical 409/500 counts to be zero.

## Environment recovered from evidence

- source SHA: `2797255bdf03558fc010f446b7141e7e3ec594f8`;
- Windows NT 10.0.26300.0, Intel Core i5-12450HX, 12 logical processors;
- host RAM 12,578,578,432 bytes;
- Docker 29.6.1, MySQL 8.4.13, Java 21.0.13.1+2, Gradle 9.8.1;
- k6 image pinned at digest
  `sha256:3d8e5c7f1d53ec59408c2ffbd9943602a0985ffcbd4a2430ec00f3ffca89796e`;
- 200 accounts, 100 target requests/s, 120-second ramp, 1,800-second hold, 50 receivers
  (one receiver for hot wallet), pool size 10 and shared-host Docker topology;
- sampler interval 2 seconds, with host/Docker/MySQL resources and ledger reconciliation after run.

Known comparability limitation: the current C11 Docker engine reports 6,059,327,488 bytes available
to Docker, while host RAM remains about 11.7 GiB. C11 must preserve and report this limitation rather
than normalize or discard a poor Phase 2 result.
