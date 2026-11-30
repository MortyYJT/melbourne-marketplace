# ADR-003 Simplified trade state machine

Status: accepted (2026-11-30), revisit if T1-V2 async path is adopted

PRD §3.1 lists PENDING_RESERVATION, FAILED, HANDOVER_PENDING, CANCEL_PENDING. In the V0
design acceptance, simulated refund and release are all local to trade_db, so each transition
is one transaction and those intermediate states carry no information. Keeping them would add
untestable transitions.

States: RESERVED → PAID_SIMULATED → COMPLETED; RESERVED|PAID_SIMULATED → CANCELLED.
Handover = two nullable columns `buyer_confirmed_at`, `seller_confirmed_at`; completion is a
conditional update requiring both, so concurrent confirms emit one TradeCompleted.
Cancellation after payment inserts a `simulated_refunds` row in the same transaction.
Expiry: RocketMQ delayed `TradeExpirationCheckRequested{tradeId, version, dueAt}` plus a DB scan
(`status='RESERVED' AND payment_due_at < now()`); both run the same conditional transition.
