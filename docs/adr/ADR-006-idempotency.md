# ADR-006 Idempotency keys

Status: accepted (2026-11-30)

- Header `Idempotency-Key` (UUID) required on: create listing, submit offer, accept/reject/
  withdraw offer, payment simulation, confirm handover, cancel trade.
- Scope: `(user_id, method + route template, key)`. Table `idempotency_keys` in the owning
  service DB: request SHA-256, status, response status+body, `created_at`; kept 24 h.
- First request inserts row `IN_PROGRESS` in its own transaction; business tx stores the
  response. Same key + same hash while in progress ⇒ 409 `REQUEST_IN_PROGRESS`; completed ⇒
  replay stored response; different hash ⇒ 422 `IDEMPOTENCY_KEY_REUSED`.
- Business uniqueness constraints still apply (e.g. one OPEN offer per buyer per listing), so
  idempotency is not the only protection.
