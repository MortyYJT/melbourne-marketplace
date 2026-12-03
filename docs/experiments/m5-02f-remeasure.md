# M5-02F: re-measure of the T5 governance fixes

Local only, same harness, method and limits as the [T5 report](t5-governance.md) (§0–§1):
two Listing JVMs + Trade + Gateway, the 40 ops/s open-loop mix, 6 s warm-up, 24 s
measured (fault 4–12 s), 3 repetitions per cell with governance order alternating,
and a DB invariant audit after every run. Cells re-run: baseline, slow Trade (1.2 s),
Trade timeout (2 s), pool (8 s table lock), limiter Redis hung.

- **Code under test:** 8d548ef. It has exactly the tree of commits 86b6b46..24c7829
  (`git diff` empty), plus the test-only T5 harness cherry-picked from main (6c417e2,
  48c64bf, e4432cd) in a scratch worktree, uncommitted. `environment.txt` records the
  staged-diff hash.
- **Not load-measured:** two later review commits. 94ca487 (single-request limiter
  re-probe, §3) and 91cd10c (one-line database-unavailable log, §4) are verified by
  tests only.
- **Run:** 2026-12-03 15:53–16:14 UTC+8, with the machine to myself (dev1 idle,
  reviewer code-only). The harness keeps the 96 MiB Metaspace cap it was measured
  under before (production is now 128 MiB). Max Metaspace: Listing 93.1 MiB, no OOM.
- **Raw data and summaries:** [results/m5-02f-remeasure/](results/m5-02f-remeasure/).
  **All 30 audits: 0 violations.**

"Before" numbers are the T5 matrix (code 2226807, [t5-governance.md §2](t5-governance.md)).
Mean ± sample sd over 3 runs. Per-class fault-phase columns with n ≤ 128 per run show
P99/max (largest or second-largest latency).

## 1. Slow but successful Trade (1.2 s): breaker on failures only

| Governance on | Before (slow-call rule) | After (failures only) |
| --- | ---: | ---: |
| Whole-run correct/s | 39.3 ± 0.6 | 42.9 ± 0.1 |
| Non-hot success | 95.8 ± 1.5% | 98.9 ± 0.2% |
| Sys errors per run | 177 ± 13 | 91 ± 2 |
| Normal publish success during fault (32/run) | 18.8% | 67.7% |
| Storm publish success during fault (159/run) | 14% | 49% |
| Storm publish P50 during fault | 13 ms | 425 ms |
| Publish success in recovery | 69% | 100% |
| Recovery time | 3,670 ± 3,200 ms | 0 |
| Peak concurrent Trade calls | 16 | 16 |

With governance off, publish success is still 100% (P50 1.22 s). The remaining
governed failures are all 503s from the bulkhead: 2 × 8 concurrent authority calls
are below the ~29 calls in flight that 24 publishes/s × 1.2 s needs. The breaker no
longer opens. Bounding concurrency is the bulkhead's job, and the breaker no longer
adds a 5 s outage on top of it. Reads, offers and trades: 100% in both arms, as before.

## 2. Trade timeout (2 s): protection kept

| Governance on | Before | After |
| --- | ---: | ---: |
| Publish success during fault | 0% | 0% |
| Publish P50 during fault (normal / storm) | 12 / 13 ms | 14 / 17 ms |
| Peak concurrent Trade calls (relay) | 22–25 | 22–26 |
| Extra failures after recovery (vs off) | 17 | 16 |
| Recovery time | 4,000 ± 1,700 ms | 4,000 ± 1,700 ms |

Each timed-out call is a transport error, so the error-ratio rule still opens the
breaker and fails fast. With governance off, the same cell stays at 1.52 s per
failure, as before.

## 3. Limiter Redis hung: 1 s skip after a failure

Measured on the **pre-CAS version** (8d548ef). At each window expiry, every request that
arrived during the re-probe went to Redis.

| Governance on, during the fault | Before | After (pre-CAS) |
| --- | ---: | ---: |
| Browse / detail / offer / publish P50 | 175–191 ms | 12–19 ms |
| Same classes, P99/max | 218–229 ms | 221–228 ms |
| Trade flow (4 gateway calls) P50 | 795 ms | 41 ms |
| Trade flow P99/max | 888 ms | 257 ms |
| Whole-run P99 | 830 ± 19 ms | 223 ± 2 ms |
| Errors / false 429s | 0 / 0 | 0 / 0 |
| Gateway CPU per run | 3.42 ± 0.14 s | 2.64 s |

With governance off, P50 is 12–42 ms. In this pre-CAS version the remaining cost was
**not** one request per second: when the 1 s window expired, every request arriving
during the 200 ms re-probe went to Redis and waited for the deadline. That is about
0.2 s of each 1.2 s cycle.
- 132 of 864 single-call operations (15.3%) took over 150 ms, against 0 of 864 with
  governance off.
- 14 of 96 trade flows took over 150 ms.
- That is why the whole-run P99 stayed at 223 ms.

Requests in the skip window fail open and count in `marketplace.limiter.unavailable`.

After review, 94ca487 makes the re-probe a single request: the request that wins a
compare-and-set on the window deadline probes with the 200 ms deadline, and the others
keep skipping. `onlyOneRequestReprobesAHungLimiterWhenTheSkipWindowEnds` verifies this
(10 concurrent requests at expiry → exactly one Redis call; all calls resume after a
successful probe). It is **test-verified, not load-measured**: the 15.3% / 223 ms
above describe the version that ran.

## 4. Pool saturation (8 s table lock): 503 instead of 500

| Fault phase, 3 runs per arm | Before off / on | After off / on |
| --- | ---: | ---: |
| Non-hot success, whole run | 87.0% / 86.4% | 87.2% / 87.5% |
| Detail failures answered 500 | 22 / 30 | 0 / 0 |
| All failures answered 503 | browse, publish, other detail | all (browse 166, detail 148 / 139, publish 54) |
| Stack traces in Listing logs | one per 500 | 0 |
| Database-unavailable WARN lines, listing-a | – | 3–5 per run |

Success rates are unchanged, as expected: the lock still makes requests wait for the
same budgets. What changes is the contract. The statement-timeout misses that used to
fail as 500 `INTERNAL_ERROR` with a stack trace now answer 503 `UPSTREAM_UNAVAILABLE`
with `Retry-After: 1` and one WARN event each. In the measured version that event's
message still carried MyBatis's multi-line `### SQL` text. 91cd10c logs the matched type
and the root cause's message on one line; it is covered by `DatabaseUnavailableTests`. The other failures were already
gateway-budget 503s and are unaffected. The pool-acquire path (`CannotGetJdbcConnectionException`,
`CannotCreateTransactionException`) does not occur under the default 30 s pool wait at
this lock length. It is covered by `ListingPoolUnavailableTests` against a real
exhausted pool.

## 5. Baseline

Both arms: 100% success, 40 correct/s, whole-run P99 59.8 ± 6.7 ms (off) and
59.0 ± 4.0 ms (on). No regression; the T5 matrix had 66 / 67 ms.

## Not measured

The same limits as T5 §7 apply: co-located generator, laptop, MQ off, one gateway,
and Metaspace cap 96 MiB in the harness. The hot-listing, Trade-down and cache-hung
cells were not re-run (the changed code is not on their paths, except Trade down's
breaker, whose failures are errors and behave as in T5).
