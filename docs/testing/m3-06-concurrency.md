# M3-06 concurrency correctness suite

Scope: PRD section 3.4, INV-01..08, synchronous V0 contracts. Real PostgreSQL 17
transactions, Redis 7.4 for the expired-holder test, and RocketMQ 5.3.2 for delivery
recovery. This is a correctness suite, not the T1 10,000-request performance run.

`OrderedRace` holds the authority row in a test transaction, starts the chosen
first caller, observes its lock wait in pg_stat_activity, queues the second, then
releases the blocker. Both callers use their normal independent claim/business
transactions. Tests alternate the first caller and assert the persisted winner.
The HTTP case bounds queuing below Listing's two-second Trade timeout. No sleeps
or random repetitions choose the winner. Expiry uses SKIP LOCKED, so its test holds
the first expiry transaction after applying, or queues cancellation then observes
BUSY and retries after commit. Future/overdue deadlines come from the DB clock.

## PRD race inventory

Test names below are in marketplace-trade unless qualified as Listing.

| PRD section 3.4 race | Test / forced branches | DB checks / invariants | Result |
| --- | --- | --- | --- |
| Seller accepts from multiple terminals | OfferTests.competingAcceptsCreateExactlyOneTrade; each offer wins once | Actual offer_id, occupation, one active Trade, exact reservation events; INV-01/03/04/05/06/08 | PASS (see run results below) |
| Buyer duplicate submission | OfferTests.duplicateSubmissionsAndReplayAreConcurrentDatabaseTransactions; same/different keys | One OPEN offer, no Trade/events, keyed replay; INV-01/05 | PASS (see run results below) |
| Accept vs unpublish | OfferListingRaceIT; accept-first and real Listing HTTP unpublish-first | One committed authority transition; reservation OR INELIGIBLE with no Trade, exact events; INV-01/03/04/06/07/08 | PASS (see run results below) |
| Payment vs timeout (and cancellation) | ExpiryTests.expiryAndPaymentArbitrateOnBothSidesOfTheDbDeadline; TradeFlowTests.concurrentPayAndCancelAlwaysEndCancelledWithAtMostOneMatchingRefund | Paid before deadline OR one timeout; payment-first/cancel-first explicitly choose one/zero refunds; INV-03/04/05/08 | PASS (see run results below) |
| Concurrent party confirmations | TradeFlowTests.concurrentConfirmationsBothSucceedAndOnlyOneCompletes; buyer-first/seller-first; confirmationRacesCancelWithExactlyOneTerminalOutcome | Both flags, one first-confirm event and one completion; complete-first/cancel-first and first-confirm/cancel-first; INV-01/02/03/04/05/08 | PASS (see run results below) |
| Late old cancellation/expiry | TradeFlowTests.simultaneousNewKeyPaymentAndCancellationRepeatsAreUnchanged; ExpiryTests.overdueExpiryIsAtomicRepeatableAndAllowsTheNextAcceptance | A real second Trade occupies; old commands cannot change its ID/version/events; INV-01/03/05 | PASS (see run results below) |
| Redis lock expires and old holder resumes — V0: no production Redis lock; demonstrates DB arbitration | TradeRecoveryTests.expiredRedisHolderResumesButCannotStealTheDatabaseReservation | Real Redisson lease expires; fresh holder accepts; old holder resumes and creates no Trade/event; INV-01/03/04/06/08 | PASS (see run results below) |
| MQ send/ACK uncertainty | OutboxMqIT real-accept phase (`-Pconcurrency-mq` for the injected failures); ExpiryInboxTests.concurrentDuplicateDeliveriesCommitOneExpiry; Listing TradabilityInboxTests.deduplicatesGuardsVersionAndEvictsOnlyAfterCommit | Real send then simulated lost sender ACK leaves PENDING; resend retains event ID/inbox count one; post-commit consumer replay creates no second release; older projection cannot regress; INV-03/05/06/07 | PASS (see run results below) |
| Occupation succeeds but order insert or projection fails | TradeRecoveryTests.failedTradeInsertAfterReservationRollsBackAndCrashClaimCanRetry; OutboxMqIT missing Listing metadata (`-Pconcurrency-mq`); existing outbox-failure tests | DB constraint fails INSERT after authority UPDATE: both roll back, OPEN offer survives. Real committed reservation survives rejected projection, then metadata restoration/resend converges; INV-01/03/05/06/07/08 | PASS (see run results below) |
| Service crash then command retry | Above insert rollback/reclaim test; TradeFlowTests.staleClaimsCannotPayAndSameKeyReclaimsAnExpiredLease; OfferTests.leasesFenceOldExecutionsAndCompletedReceiptsExpireAfter24Hours | Persisted unfinished claim, expired lease, rejected old token, one recovered effect; committed receipt replay has no effects; INV-03/05/07/08 | PASS (see run results below) |

## Invariant oracle

`TradeInvariants` queries committed rows after each strengthened race. It checks:

- INV-01/02/03: zero/one active Trade, exact RESERVED activeTradeId, no active Trade
  for other authority states; exactly one completed Trade iff authority is SOLD.
  TradeRecoveryTests.soldListingCannotReopenAndMoneyAlwaysComesFromItsOffer also
  attempts fresh accept, publish, unpublish and cancellation after completion.
- INV-04: callers supply expected outcomes/events for each forced ordering. The
  checker reconciles final state, versions, occupation and audits independently
  of HTTP status codes. Expiry/cancel explicitly asserts the winning reason.
- INV-05: contiguous lifecycle event versions equal current Trade version, one
  completion/cancellation per terminal Trade, exact scenario-supplied event counts
  including expiry triggers, stable UUIDv7 envelope IDs/versions/correlation, and
  the latest authority snapshot agrees with the authority row.
- INV-06/07: the Redis stale-holder and real HTTP/MQ failure tests invoke the same
  checker while hints/projections are stale or missing, and after recovery. The
  transaction/claim/inbox/outbox assertions are in those tests, not inferred from
  the checker alone. V0 has no ES/Redis reservation path; this is not a V2 Lua test.
- INV-08: Trade buyer/seller/listing/currency/amount match the accepted offer; every
  payment/refund uses that amount/currency and refund references its own payment.
  At most one audit of each kind, required audits per state, and the final event's
  audit IDs/status/amount/update time match the actual Trade/audit rows.

Crash windows use a forced SQL failure, a persisted claim with its lease advanced
and a fenced stale caller; they do not claim an OS/JVM-kill experiment. Send ACK
loss is injected after the real broker accepts the message. Consumer ACK loss is
modelled by re-entering the real transactional inbox with the committed event ID.
No serial state-machine simulator substitutes for database execution.

## Run

JDK 21 and Docker are required. From the repository root:

```sh
export JAVA_HOME="$HOME/.local/jdks/temurin-21/Contents/Home"
./mvnw -q -pl marketplace-trade,marketplace-listing -am verify
```

Surefire runs the fast races; Failsafe runs the existing packaged Listing and
basic RocketMQ expiry fixtures in ordinary verify. The expanded all-in-one run
measured about 129 seconds, beyond the requested approximate two-minute budget.
Only the extra real-MQ lost-ACK/missing-projection injection therefore needs:

```sh
./mvnw -q -Pconcurrency-mq -pl marketplace-trade,marketplace-listing -am verify
```

That profile reuses the same broker fixture, with a 30-second rather than 15-second
TTL to allow controlled projection failure and replay before expiry. Default
verify retains the existing real broker outage/retry and exact-time expiry checks;
it does not skip that test.
Reports are in each module's target/surefire-reports and target/failsafe-reports;
child Listing logs remain under Trade's target directory. Final timed command
results are recorded below; these durations are not throughput measurements.

### Timed verification results

- Default command: PASS, 137 tests, zero failures/errors/skips, 116.22 seconds
  (`/usr/bin/time -p`, JDK 21, local Docker).
- `-Pconcurrency-mq`: PASS, 137 tests, zero failures/errors/skips, 138.12 seconds.
  Output: `MQ RECOVERY PASS: committed reservation survives projection failure and
  lost send/consumer ACKs`, followed by `MQ EXPIRY PASS` and Listing AVAILABLE v3.

Totals per command: common 9, Listing 60, Trade Surefire 66 and Trade Failsafe 2.
No production correctness bug was found. The only production edits are the two
lead-requested LOWs: expected retry logging at INFO, and removing the standalone
occurredAt parse (the DTO now types it as Instant so decoding still rejects invalid
timestamps).

Both ordered HTTP outcomes were asserted in one run: accept wins with a RESERVED
Trade and unpublish VERSION_CONFLICT; unpublish wins with INELIGIBLE authority,
accept LISTING_LOCKED and zero Trades. Other deterministic races assert their
winning DB identity, confirmation flag or cancellation reason, rather than merely
allowing either HTTP response.
