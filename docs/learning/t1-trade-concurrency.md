# T1: Trade concurrency — interview notes

## Design and reasons

Trade owns tradable_listings. Listing status, Redis and future ES are read models
or hints; they cannot grant a reservation. Accept locks authority before the offer,
checks eligibility, conditionally reserves, inserts the Trade, accepts the offer
and writes its receipt/outbox in one PostgreSQL transaction. A partial unique index
also prevents two RESERVED/PAID_SIMULATED Trades for one listing. SOLD is terminal.
Money is immutable offer -> Trade -> payment/refund cents, not current Listing price.

Public mutations claim an ADR-006 row separately, then fence its 30-second token
under a row lock before business writes. Completed receipts replay for 24 hours.
An old worker cannot finalize a new claim. Internal eligibility command receipts
instead insert inside the business transaction; expectedVersion prevents reapply.

Entry points: [OfferExecution](../../marketplace-trade/src/main/java/com/melbournemarketplace/trade/OfferExecution.java),
[TradeExecution](../../marketplace-trade/src/main/java/com/melbournemarketplace/trade/TradeExecution.java),
[Claims](../../marketplace-trade/src/main/java/com/melbournemarketplace/trade/Claims.java),
[V2 schema](../../marketplace-trade/src/main/resources/db/migration/V2__trade_model_and_outbox.sql).

## Alternatives and failure modes

- V0 uses row locks plus conditional updates/unique constraints. Pure optimistic
  retries could shorten lock holds but amplify conflicts on hot listings; no
  measured V0/V1 comparison exists yet.
- Lua can atomically preclaim within Redis; Redisson can serialize cooperating
  callers. Neither atomically commits PostgreSQL or survives a stale holder by
  itself. V2 needs tokens, compensation and evidence of benefit before adoption.
- Java synchronized/CAS protects one JVM, not multiple service processes. Adding
  JVM, Redis and DB locks mechanically adds failure modes without replacing the DB.
- Accept/unpublish serialize on authority. Reservation increments version; a stale
  unpublish conflicts, never reports success. Submit takes FOR SHARE so completion
  cannot miss a concurrent OPEN-offer insert.
- Payment, both confirmations, cancellation and expiry lock authority then Trade.
  First confirmation changes one timestamp; second completes and makes SOLD.
  Paid cancellation refunds once. Old cancellation/expiry must match occupation.
- [ExpiryService](../../marketplace-trade/src/main/java/com/melbournemarketplace/trade/ExpiryService.java)
  samples DB time after locking; early/busy triggers retry, scan supplies liveness.

## Measured evidence and limits

[M3-06](../testing/m3-06-concurrency.md) recorded 137 passing tests: ordinary verify
116.22 s, extended MQ recovery 138.12 s. Test-only PG lock queues force both accept/
unpublish and payment/cancel winners; a test-only Redisson lock demonstrates that
the DB arbitrates; V0 uses no Redis reservation.
The invariant checker reads actual occupation, accepted-offer money, audits and
exact event effects. SQL failure/reclaim represents crash windows, not a JVM kill.
[T2 round 1](../experiments/t2-round1.md) adds real broker/consumer/publisher-process
fault evidence: 1,200 real Trade records with simulated payment/cancellation across six faults, with no
reconciled money/occupation/event invariant violations.

[Round 2](../experiments/t1-t2-round2.md) adds the 10,000-request run: four batches of 2,500
competing requests on two Trade instances against one pinned PostgreSQL, open loop, warm-up
plus 3 repetitions at 1,000/s and 4,000/s. Every batch of every repetition passed: exactly one
Trade per contested listing, 0 errors, 0 timeouts, 0 deadlocks. 1,000/s kept up in every batch
(completed throughput equals the arrival rate); at 4,000/s the hot listing completed about
1,180/s. That ceiling is lock serialization on the authority row (PG used about 0.64 of one
core while 18 backends waited), it includes the host-to-Docker round trip, and the 4,000/s
latencies are from a 0.625 s burst, not a steady state. V1 (optimistic-only) was not compared
and V2 (Redis Lua) was not built. These are local experiments on synthetic data.

## Likely questions

1. **What prevents overselling?** Conditional authority transition and the partial
   active-Trade unique index in the same local transaction.
2. **Why is the unique index alone insufficient?** Completed Trades leave its active
   predicate; terminal SOLD authority prevents a later new reservation.
3. **Why one lock order?** Authority-first prevents opposing operations from taking
   authority/Trade locks in reverse order and deadlocking.
4. **Why not use only Redisson?** Expired holders can resume; DB guards must still
   reject their obsolete intent. Redis cannot commit the Trade database atomically.
5. **What does the idempotency key protect?** Re-execution of the same scoped intent;
   it does not arbitrate different buyers or replace business uniqueness.
6. **How is a crashed claim recovered?** Same-key/hash retry reclaims its expired
   lease; the execution token is checked under lock before any business effect.
7. **What happens at the payment deadline?** DB time <= dueAt permits payment;
   strictly later rejects. A timer never overrides the stored state/occupation.
8. **Can both confirmations succeed?** Yes, serialized distinct timestamps: one
   first-confirm event and one completion; repeats add no version/event.
9. **How is refund correctness protected?** Unique refund per Trade, reference to
   that Trade's payment, immutable cents and cancellation/release in one transaction.
10. **How were races proved?** Force a real DB lock order and reconcile committed
    rows and events, rather than treating a 201/409 pair as sufficient evidence.
