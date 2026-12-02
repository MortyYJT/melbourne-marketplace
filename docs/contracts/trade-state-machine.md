# Trade protocol (M3-00 draft)

Normative companion to [trade-api.yaml](trade-api.yaml), subject to lead/independent
review before M3 implementation. ADR-003's synchronous V0 overrides the PRD's
intermediate trade states. The approved policy decisions are listed in README.

## Actors, money and reads

JWT `sub` identifies the caller. Trade verifies authentication/ownership itself;
gateway additionally checks revocation. Only stored buyer/seller read an offer or
trade: unrelated callers get 404; an associated participant with the wrong role
gets 403. Self-offer submission gets 403. List routes scope to JWT subject before
applying role/listing/status filters, use page=0, size=20 (1..100), page<=10000,
and createdAt DESC/id DESC. Responses are no-store. No exact address, contact,
payment credential, counterparty email or arbitrary client-supplied actor ID.

An offer freezes `amountCents`; acceptance copies it into the trade. Payment and
full refund simulations copy the trade amount/currency, never Listing's current
price (INV-08). Cents are integer AUD, 0..9007199254740991. Simulations move no
actual funds. A buyer changes an OPEN offer's amount by withdrawing and submitting
a new offer; there is no offer-edit endpoint.

## State and transition tables

Trade version starts at 1 and increases once per actual state/confirmation change.
Each confirmation timestamp is nullable and server-generated, not a separate state.
`paymentDueAt` is acceptance DB time + configured reservation TTL (default 30 min,
shortenable in tests). It never changes. There is no automatic paid-handover expiry
in this draft; paid participants can cancel until completion, including after one
confirmation. Replay/no-op does not change version, timestamps, audit rows or outbox.

| From -> to | Operation / actor | Atomic effects and guards | Invariants |
| --- | --- | --- | --- |
| No trade -> RESERVED | Accept OPEN offer / seller | Authority ELIGIBLE -> RESERVED with new activeTradeId; insert trade, accept/link offer, freeze amount; enqueue TradeReserved, expiry check and authority snapshot | INV-01/02/05/06/07/08 |
| RESERVED -> PAID_SIMULATED | Payment simulation / buyer | Matching occupation, DB clock <= paymentDueAt; insert one simulation; emit TradePaymentSimulated | INV-03/04/05/08 |
| PAID_SIMULATED -> same | First distinct handover confirmation / corresponding participant | Set own timestamp only; bump version; emit TradeHandoverConfirmed | INV-03/05 |
| PAID_SIMULATED -> COMPLETED | Other participant confirms / buyer or seller | Both timestamps required; matching authority becomes SOLD, activeTradeId cleared; expire other OPEN offers; emit one TradeCompleted + authority snapshot | INV-01/02/03/04/05 |
| RESERVED -> CANCELLED | Cancel / either participant | Release only this occupation to ELIGIBLE; derived BUYER_CANCELLED or SELLER_CANCELLED; emit TradeCancelled + authority snapshot | INV-03/04/05/07 |
| RESERVED -> CANCELLED | Expiry / timer or scan | Exact stored trade/version/dueAt, DB clock > paymentDueAt, matching occupation; reason PAYMENT_TIMEOUT, no payment/refund; same cancellation path | INV-03/04/05/07 |
| PAID_SIMULATED -> CANCELLED | Cancel / either participant | Insert one full simulated refund referencing the payment, then release matching occupation; emit TradeCancelled + authority snapshot in same TX | INV-03/04/05/07/08 |
| COMPLETED / CANCELLED -> terminal | No reopening | No new transition; only the documented unchanged responses below | INV-02/03/05 |

Offer version starts at 1; amount, buyer, seller and listing are immutable.

| From -> to | Actor / condition | Trade/authority effect |
| --- | --- | --- |
| No offer -> OPEN | Buyer, not seller; authority ELIGIBLE; no existing OPEN buyer/listing offer | None; an offer is not a reservation |
| OPEN -> ACCEPTED | Seller; atomic reservation wins | Create/link exactly one trade; offer remains ACCEPTED even after that trade cancels |
| OPEN -> REJECTED | Seller | None |
| OPEN -> WITHDRAWN | Buyer | None; accepted offers must use trade cancellation instead |
| OPEN -> EXPIRED | System, when a trade completes and authority becomes SOLD | Close remaining OPEN offers in completion TX; no independent offer TTL/job |

Other OPEN offers stay OPEN during reservation, cancellation and unpublish; after
release/republication they may be accepted at their original offered amount.
There is no ACCEPT_PENDING in synchronous V0 and no extra offer events.
Trade/authority events below are the declared P0 event contracts.

New-key unchanged responses: reject an already REJECTED offer, withdraw an already
WITHDRAWN offer, pay an already PAID_SIMULATED trade, repeat one's confirmation in
PAID_SIMULATED or confirm COMPLETED, and cancel CANCELLED return 200 unchanged.
Other illegal state operations return 409 STATE_CONFLICT. Payment on terminal
trades conflicts; same-key historical replay still precedes these checks.

## Acceptance and local transaction boundary

Trade alone validates seller/eligibility against `tradable_listings`; Listing's
possibly stale public/cache/search status never permits an offer or reservation.
No synchronous Listing call or cross-service DB access occurs in these commands.

Every trade mutation (accept, pay, either confirmation, cancel, expire and complete)
locks the authority row first, then the trade row (or inserts it for accept), before
related offer updates. Keep this order even when authority state does not change,
so these operations cannot deadlock by acquiring authority/trade in reverse order.
Offer-only reject/withdraw do not later acquire authority. submitOffer takes
`FOR SHARE` on authority through the offer insert/commit: completion's authority
write lock waits for existing submissions, and submissions waiting on completion
see SOLD. Expiring OPEN offers therefore cannot miss a concurrent insert.
Derive observed versions inside the TX, not from client fields.
Acceptance performs the conditional reservation (schematic SQL):

```sql
UPDATE tradable_listings
SET status='RESERVED', active_trade_id=:new_trade_id, version=version+1
WHERE listing_id=:listing_id AND seller_id=:seller_id
  AND status='ELIGIBLE' AND version=:observed_authority_version;

CREATE UNIQUE INDEX one_active_trade_per_listing ON trades(listing_id)
  WHERE status IN ('RESERVED','PAID_SIMULATED');
CREATE UNIQUE INDEX one_open_offer_per_buyer_listing ON offers(buyer_id,listing_id)
  WHERE status='OPEN';
```

Lock/check authority (SOLD -> LISTING_SOLD; RESERVED/INELIGIBLE -> LISTING_LOCKED;
missing -> NOT_FOUND), then lock/check offer OPEN before any reservation write.
A losing accept has no trade, leaves its
offer OPEN and stores its final 409. Reusing the winning key replays original 201;
a new key for an ACCEPTED offer cannot create another trade. Withdraw/reject racing
accept also use the offer's conditional OPEN transition. A business insert/outbox
failure rolls back the reservation; never persist an occupation without its trade.
The unique index also guards programming errors, but only terminal authority SOLD
prevents a new trade after completion.

Payment/either confirmation/completion/cancel/expiry lock authority before trade
and must match `active_trade_id=:trade_id` and legal
trade/authority state; release increments authority version and clears only that
ID. Unique `simulated_payments(trade_id)` / `simulated_refunds(trade_id)` protect
audit rows. Refund amount/payment reference are derived, never requested. A stale
timer/cancel for an already closed trade is a no-op; it cannot release a later one.
An unexpected invariant mismatch during a new active transition rolls back and
returns/logs INTERNAL_ERROR; it must not pretend to release someone else's trade.

## ADR-006 public command outcomes

All seven mutations require a key and validated JSON body (empty `{}` for actions).
Scope is `(user_id, method + route template, key)`; hash effective input plus the
concrete listing/offer/trade ID. Authenticate and authorize before lookup/replay.
Use the existing idempotency table: claim IN_PROGRESS in its own TX, with a
30-second lease/token; business effects, final response and outbox commit together.
The same key/hash reclaims a lapsed lease; an old holder cannot finalize after a
new token takes over. Unfinished rows are not removed merely for being >24h old.
The business TX locks/checks the current claim token before domain writes and
holds that claim lock through final completion; fencing is not just a response check.
No separate journal, operation resource or recovery endpoint.

| Result | Public HTTP/code | Idempotency/business effect |
| --- | --- | --- |
| Submit / accept commits | 201 offer / trade; accept has stable Location | Complete row with original result |
| Other mutation / documented no-op commits | 200 snapshot | Complete row; no-op creates no business event/version/audit |
| Final business conflict | 409 OFFER_ALREADY_OPEN / STATE_CONFLICT / LISTING_LOCKED / LISTING_SOLD / PAYMENT_DEADLINE_PASSED | Store final error; no rejected business effects |
| Same key/hash still executing | 409 REQUEST_IN_PROGRESS | Transient; retry same key/body, no competing duplicate effect |
| Same scoped key, changed valid input/target | 422 IDEMPOTENCY_KEY_REUSED | Preserve original row/result |
| Auth/authorization/validation fails before claim | 400/401/403/404 as documented | No business mutation or keyed result |
| Unexpected failure / uncertain transport | 500 INTERNAL_ERROR or 503 UPSTREAM_UNAVAILABLE / no response | Never infer rejection; retain original key/body for retry |

Completed status/body (and Location when present) replay for 24h after completion
with fresh correlation transport metadata. Replay comes before current state,
deadline and version checks: a receipt is historical; GET gives current progress.
On a crash before business commit, DB rolls back effects and same-key lease reclaim
can retry; after commit the final result is already durable. Public local commands
need no Listing-style UNCERTAIN cross-service command row. Different keys may
compete; authority/state/unique constraints still decide, not the execution lease.
Internal eligibility commands keep their existing distinct rule: their idempotency
insert is inside the business TX, so no intermediate claim commits (M2-01).

## Expiry and races (M3-05 / PRD section 3.4)

Schedule `TradeExpirationCheckRequested{tradeId,version,dueAt}` through the outbox
at reservation. Use a delayed message delivery target of paymentDueAt, retaining
the same eventId/version/dueAt across publish retries. Delivery time is not authority.
ADR-008 has no outbox deliver-at column: the M3-04 publisher sends with RocketMQ 5's exact
deliver timestamp taken from payload `dueAt` (no delay levels); do not add a column.

Both consumer and periodic bounded DB scan call the same conditional expiry:
trade RESERVED, exact candidate ID/version/deadline, `payment_due_at <` DB clock
sampled **after locking**, plus matching RESERVED authority/activeTradeId. Payment
is allowed at equality; expire only after it, so there is no unchecked boundary.
Late payment returns PAYMENT_DEADLINE_PASSED without a payment/audit/state change.
It may remain visibly RESERVED/overdue until a worker commits cancellation; no fake
success or extra EXPIRED trade state. Paid trades never expire in this policy.

The bounded fallback scan runs every 60 seconds. It uses an index on
`(payment_due_at,id) WHERE status='RESERVED'`, discovers
current candidates and then applies the same authority-first lock order; do not
hold trade locks while waiting for authority. It supplies liveness when delivery
is lost/delayed. A not-yet-overdue MQ check by the DB clock returns
`RECONSUME_LATER`; roll back its inbox insertion so redelivery can recheck it.
Do not ACK an early check as a completed no-op. For other MQ outcomes,
inbox insertion, safe no-op or expiry/correct release, and resulting
outbox commit before ACK. Transient DB failure rolls back and retries. A scan needs
no synthetic inbox ID: the conditional state transition is its duplicate guard.

| Race | Required stable outcome |
| --- | --- |
| Two accepts / expired Redis lock holder | One reservation/active trade; other accept 409. DB guards decide even if a Redis lock expires |
| Accept vs unpublish | Same authority row: reservation wins -> unpublish 409 VERSION_CONFLICT (stale expectedVersion) or LISTING_LOCKED; never success. Unpublish wins -> accept LISTING_LOCKED |
| Accept vs withdraw/reject | One OPEN transition wins; no accepted-and-withdrawn offer |
| Pay vs expiry/cancel | One legal DB outcome; no payment after the strict expiry boundary; paid cancel refunds once |
| Concurrent confirmations / last confirm vs cancel | Both parties can succeed; one completion, or cancellation with one refund; never both terminal outcomes |
| Old expiry/cancel after a new reservation | No change to the newer activeTradeId/version |
| Lost HTTP reply, MQ send or ACK; crash | Same-key response replay, stable outbox eventId/inbox dedup; rollback leaves no partial business/outbox result |
| Projection failure / event reordering | Trade stays authoritative; inbox+newer version repairs Listing, never a cache-driven rollback |

The M2 eligibility command check order stays seller, expectedVersion, then
transition. Reservation increments authority version, so a frozen stale unpublish
usually gets VERSION_CONFLICT; LISTING_LOCKED applies when Listing already saw
RESERVED and sent its version. Never change that order to force a locked response.

## Event transport and ordering

| Schema / topic | Aggregate / version | Consumer purpose |
| --- | --- | --- |
| Existing ListingTradabilityChanged / `trade_listing_tradability_v1` | TradableListing, listingId / authority version | Listing status projection only |
| Trade lifecycle / `trade_lifecycle_v1` | Trade, tradeId / Trade version | Full progress/audit/notification snapshot |
| TradeExpirationCheckRequested / `trade_expiration_v1` (delayed) | Trade, tradeId / expected scheduled version | Conditional expiry trigger, not a projection snapshot |

Tags equal eventType, broker message keys equal eventId. Each real Trade change
emits one lifecycle event; the first confirmation uses TradeHandoverConfirmed,
the completing confirmation uses TradeCompleted only. Acceptance additionally
enqueues an expiry trigger with a different eventId at the same Trade version.
Outbox uniqueness is eventId, not just aggregate/version; distinct event types can
share a version. Trade and listing-authority version sequences are independent.

Every producer event retains original eventId, occurredAt, correlationId, payload
and aggregate version across retry/replay. Lifecycle occurredAt equals updatedAt;
authority occurredAt remains its own transition timestamp. No FIFO/global order
is assumed. Lifecycle/projection consumers commit inbox(eventId) plus newer full
snapshot application atomically, then ACK; gaps and older duplicates are safe.
The first valid full Trade snapshot may initialize a read model even at version>1;
Listing projections still require the existing owned Listing metadata row.
Expiry uses version **equality**, not newer-than projection logic. Unknown schema
or aggregate data retries or enters observable quarantine, never silent success.
Consumers tolerate additive fields; breaking semantics need reviewed schema/topic
versioning. Listing never releases/reserves from lifecycle events: it consumes
only its existing authoritative tradability snapshots. No price/address is added
to that existing ListingTradabilityChanged schema.
