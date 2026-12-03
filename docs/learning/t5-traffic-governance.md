# T5: traffic governance and performance diagnosis — interview notes

## Design and entry points

Governance (ADR-012) is a set of **local admission and isolation** decisions, not a
correctness mechanism. PostgreSQL authority in Trade still decides every tradability,
offer and trade outcome; governance only decides which requests are allowed to try.
`GOVERNANCE_ENABLED` switches the admission/isolation parts; timeouts are always on.

| Concern | Where | Toggled by `GOVERNANCE_ENABLED`? |
| --- | --- | --- |
| Per-IP / per-user / auth-route token buckets in cache Redis, fail open | [GatewayGovernance](../../marketplace-gateway/src/main/java/com/melbournemarketplace/gateway/GatewayGovernance.java), [GatewayTokenBucket](../../marketplace-gateway/src/main/java/com/melbournemarketplace/gateway/GatewayTokenBucket.java), [token-bucket.lua](../../marketplace-gateway/src/main/resources/governance/token-bucket.lua) | yes |
| Per-gateway Sentinel QPS caps (auth 20, reads 200, writes 50) | GatewayGovernance | yes |
| Hot listing detail (40/s/ID/instance) and hot offer (5/s/ID/instance) | [ListingHotKeys](../../marketplace-listing/src/main/java/com/melbournemarketplace/listing/ListingHotKeys.java), [OfferHotKeys](../../marketplace-trade/src/main/java/com/melbournemarketplace/trade/OfferHotKeys.java) | yes |
| Listing→Trade bulkhead (8 concurrent) + breaker (≥50% errors, open 5 s; the ≥50% > 1 s slow-call rule was removed in M5-02F) | [TradeAuthorityGuard](../../marketplace-listing/src/main/java/com/melbournemarketplace/listing/TradeAuthorityGuard.java) | yes |
| Gateway 10 s outer budget, 500 ms connect / 3.5 s response per route | [GatewayBudgets](../../marketplace-gateway/src/main/java/com/melbournemarketplace/gateway/GatewayBudgets.java), gateway `application.yml` | no |
| Listing→Trade 500 ms connect / 1.5 s read | [TradeClientConfiguration](../../marketplace-listing/src/main/java/com/melbournemarketplace/listing/TradeClientConfiguration.java) | no |
| Listing cache Redis 300 ms timeouts, no retries | [ListingRedisConfiguration](../../marketplace-listing/src/main/java/com/melbournemarketplace/listing/ListingRedisConfiguration.java) | no |

Request chain for a publish: browser → nginx → Gateway (JWT + denylist → Sentinel
category cap → Redis token buckets, 200 ms deadline, fail open → route with 3.5 s
response timeout) → Listing Tomcat thread → idempotency claim transaction (Hikari) →
`TradeAuthorityGuard` (bulkhead/breaker) → HTTP to Trade (1.5 s read) → finish
transaction. No DB transaction spans the HTTP call, so the Trade wait occupies a
Tomcat thread but not a pooled connection.

## Principles and alternatives

- **Rejection is not failure, but it is not success either.** Count 429 separately
  from 5xx, and never report a P99 computed only over admitted requests: a limiter
  that rejects everything has a perfect P99.
- **Fixed window** is one `INCR` per window: cheap, but admits up to 2× the limit
  across a boundary. **Sliding log** is exact but stores one member per admitted
  request (memory O(limit) per key). **Token bucket** stores two numbers, allows a
  configured burst (capacity) and then a steady rate — the right shape for human
  traffic that clicks in bursts. The production script uses Redis `TIME`, so clients
  cannot skew each other's clocks.
- **Local vs global limits.** Sentinel hot-key thresholds are per instance: with two
  Listing instances behind round-robin, the effective fleet limit is about 2× the
  configured one. Redis buckets are global but best-effort (evictable, fail open).
- **Fail open vs fail closed.** The limiter fails open because it protects capacity,
  not security; the denylist fails closed because it is an authentication decision.
  A hung (not dead) Redis must still be bounded: the Lettuce request queue is capped
  at 256 and commands time out at 150 ms (M5-02 review finding).
- **Breakers trade availability for protection.** A breaker opened by *slow* calls
  turns slow successes into fast failures. That is only worth it when the slow calls
  are consuming something shared (threads, connections, the downstream itself).
- **Bulkhead = concurrency cap on one dependency**, so a slow dependency can hold at
  most N threads. Without a shared resource being exhausted, it just rejects.
- **Timeout ordering.** Inner budgets should be shorter than outer ones; otherwise
  the inner layer keeps working on requests the caller has already abandoned.
  Pool acquisition is a timeout too (Hikari default 30 s). But a shorter bound is not
  automatically better: in the T5 case it freed threads and cost successes (see Q6).
  Measure the user outcome, not only the resource curve.
- **Virtual threads** make blocking IO cheap in threads, not free in resources:
  the DB pool, the downstream's capacity and any bulkhead still cap concurrency.
  The reactive gateway never blocked a thread per request in the first place.
- **No retries added.** Each layer that retries multiplies load during an outage;
  owner retries reuse the same Idempotency-Key and are bounded by the caller.

## Measured evidence and limits

Full numbers, environment, variance and gaps: [T5 report](../experiments/t5-governance.md).
At laptop scale (two Listing JVMs, 40 ops/s mix, 3 repetitions per cell), the evidence
supports these statements:

- Governance on cost no measurable baseline latency (P99 66 vs 67 ms) and ~8% gateway CPU.
- Hot-key caps rejected 33% of hot reads and 59% of hot offers, with no measured non-hot
  benefit, because L1 already absorbed the hot ID.
- With a slow-but-succeeding Trade (1.2 s), the breaker and bulkhead cut publish success
  to 14–19% with no shared resource near exhaustion: a cost, not a win, at this load.
- With Trade timing out, governance turned 1.5 s failures into ~12 ms failures and halved
  in-flight calls to Trade; recovery took 3–4 s longer on average (breaker open window).
- A hung limiter Redis failed open with no errors but ~200 ms added per gateway call
  (M5-02F: 1 s skip plus a single re-probe).
- No fault ever produced a DB invariant violation (48 matrix runs plus every
  comparison run).
- The diagnosis case located a real bottleneck, but the candidate fix measured worse
  and was reverted.

It does not support capacity claims for the server, async/MQ behaviour, or
multi-gateway limits.

## Likely interview questions

1. **Why a token bucket and not a sliding window?** Same long-run rate, two fields of
   state instead of one entry per request, and an explicit burst allowance. The
   measured cost: at limit 50/s the bucket admitted 99 in the first second of a 2×
   overload and 74 per burst after idle gaps; a sliding log never exceeded 50 in any
   1 s interval but used 840 bytes per key versus 136.
2. **Why does fixed window admit 2×?** Each window resets independently; 50 requests
   at the end of one window and 50 at the start of the next all passed within 100 ms
   in the harness (100 admitted in 1 s against a limit of 50).
3. **Is the hot-key limit global?** No — per instance. Two instances double it. A
   global per-listing limit would need a shared counter and adds a Redis hop to every
   detail read; ADR-012 chose not to.
4. **What happens if the limiter Redis hangs?** Every admission waits up to 200 ms then
   fails open (M5-02F: 1 s skip plus a single re-probe); the queue is bounded so heap stays flat. Users see added latency, not
   errors and not 429s.
5. **Why can a breaker make things worse?** If the dependency is slow but still
   succeeding and nothing shared is exhausted, opening converts successes into 503s.
6. **What did the case study find?** An 8 s table lock made browse, cache-miss and
   publish requests wait for a Listing connection (Hikari default 30 s) far beyond the
   gateway's 3.5 s budget. Browse queries have no statement timeout and held all 5
   connections; `find` has a 2 s one, so some misses failed earlier as 500
   (`QueryTimeoutException` falling into the catch-all handler). Tomcat hit 50/50 and monitoring went blind. Thread dumps,
   JFR park time (~200–250 s per run in `getConnection`) and `pg_stat_activity` (10
   sessions on `Lock/relation`) agreed. Cache hits never took a connection; they
   stopped because L2 entries expire after 4–5 s. Bounding acquisition to 1 s freed
   threads but cut non-hot success from 87% to 78.5%, since late arrivals that would
   have completed after the lock cleared now failed. 3 s scored 85%. So the change was
   reverted. The honest answer is "located, tried, measured worse, reverted", plus the
   levers that would actually help (bounded stale reads, a browse bulkhead, lock/
   statement timeouts).
7. **Do virtual threads remove the need for pool sizing?** No. They remove the thread
   limit; the Hikari pool, the downstream and the bulkhead remain the limits. Measured:
   at 160 publishes/s with 400 ms Trade latency, 2 × 20 platform threads completed 32%
   (gateway 3.5 s timeouts while Listing kept working on abandoned requests); virtual
   threads completed 100% but concurrent Trade calls rose from 40 to 70–84.
8. **Why is the gateway not part of the virtual-thread comparison?** It is Netty/
   Reactor: a few event-loop threads multiplex all requests; nothing blocks per request.
9. **How do you avoid coordinated omission?** Open-loop schedule, latency measured from
   the scheduled arrival, one virtual thread per arrival so slow responses don't delay
   later sends; generator lateness is reported.
10. **Can these numbers go on a resume?** Only the specific measured statements in the
    report, with their conditions (laptop, co-located generator, 40 ops/s mix).
