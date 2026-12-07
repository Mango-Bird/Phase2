# C11-B — QA01–QA10 evidence matrix r1

Integration source: `038791a3ca3718c1014242114b71f0e1e037d95b`. Full backend độc lập trên
MySQL 8.4 thật: **371/371 PASS, 0 failure/error/skip**. Đây là kết quả kỹ thuật để A review, không
phải A acceptance.

| QA | Owner | Requirement/scenario | Actual/evidence | Trạng thái |
|---|---|---|---|---|
| QA01 | A/C04 | 100 concurrent duplicates qua hai instance; một money/history/outbox effect | Exact replay và one-effect; full suite PASS | PASS |
| QA02 | A/C05 | Competing 80/70 spend, no negative/double/partial money | Đúng một success; overflow/range và opposite transfer giữ invariant | PASS |
| QA03 | A/C05 | Fresh retry, rollback ở fault points, bank/payment serialization | MySQL deadlock retry sau rollback; fault points zero partial state | PASS |
| QA04 | A/C04/C06 | Lost response/restart replays durable snapshot, no second outbox | Restart/replay và outbox atomicity PASS | PASS |
| QA05 | B/C07 | Scheduler thật, outage >=300 s, backlog 15.000, drain <120 s | Full suite: outage 300,019 s, 15.000 Payment success/0 fail, drain 84,018 s, zero DEAD/duplicate | PASS; combined run FAIL retained |
| QA06 | B/C07 | Two-instance fencing/crash recovery/inbox atomic dedupe | Two app contexts và 8 worker/inbox cases PASS | PASS |
| QA07 | B/C03 | Module boundaries/cycles/internal imports và negative fixtures | Positive rules + 12 negative fixtures PASS | PASS |
| QA08 | B/C11 | Median RPS >= -10%; median p95 <= +10%; all run gates PASS | RPS -1,957% PASS; p95 +415,478% FAIL; 4/4 run gates PASS | **FAIL — C11-PERF-01** |
| QA09 | B/C10 | Healthy zero false positive; seeded mismatch/missing history; snapshot nhất quán | 11 integration scenarios PASS; official runs zero finding | PASS |
| QA10 | A/C09/C08 | Actor ownership/security observability trên wallet/history/detail | Security/observability, wallet HTTP và history ownership PASS | PASS |

Targeted combined campaign có 100/101 PASS; QA05 duy nhất FAIL vì drain 3.395/15.000 trong 120,069
sau khi nhiều Spring/MySQL context cùng chạy. Không xóa run này. QA05 sau đó PASS độc lập và PASS
trong full suite với cùng production component/config. Chi tiết ở `c11-b-failure-campaign-r1.md`.

QA08 là blocker acceptance và contract vẫn **PROPOSED / IN PROGRESS — NOT ACCEPTED**.

## Trạng thái handoff và CI

- Raw artifact handoff run [`47668956808`](https://github.com/Mango-Bird/Phase2/actions/runs/47668956808)
  đã **SUCCESS** trên SHA `81149adaad8567de476f60d9d5c9b02c728036f8`. Bốn artifact còn tồn tại,
  chưa expired và GitHub ghi thời điểm hết hạn từ `2027-01-05T15:48:24Z` đến
  `2027-01-05T15:48:31Z` (30 ngày).
- Required CI r1 run [`47671044902`](https://github.com/Mango-Bird/Phase2/actions/runs/47671044902)
  đã **SUCCESS** trên SHA `7759388a16de4a244b3a6ca5a299b810c057f57c`.
- Review-fix SHA `9687c2017f7aebd1947fe722a07f36dddb49d52f` có push CI
  [`47891110877`](https://github.com/Mango-Bird/Phase2/actions/runs/47891110877) và PR CI
  [`47891124160`](https://github.com/Mango-Bird/Phase2/actions/runs/47891124160) đều **SUCCESS**.
  Artifact có 54 JUnit XML, **371/371 PASS**, 0 failure/error/skip; harness **45/45 PASS**.
- Mọi commit tài liệu sau SHA trên vẫn phải có required CI riêng; không dùng SUCCESS của một SHA để
  suy diễn trạng thái cho SHA khác. Trạng thái head cuối cùng được theo dõi trong PR #19.
- A review và quyết định đối với `C11-PERF-01` vẫn còn mở. Không có mục nào ở đây tự đánh dấu
  C11-B ACCEPTED.
