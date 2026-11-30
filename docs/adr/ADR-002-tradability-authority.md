# ADR-002 Trade Service owns tradability

Status: accepted (2026-11-30)

## Context
PRD §3.2: exactly one place must decide whether a listing can be reserved, unpublished or is
sold. Two services deciding independently breaks INV-01/INV-02.

## Options
1. Listing owns status; Trade asks Listing before reserving (distributed check-then-act, racy).
2. Trade owns `tradable_listings`; Listing status is a versioned projection (chosen).
3. Shared table / cross-service transaction (forbidden by PRD).

## Decision
Option 2, protocol in `ARCHITECTURE.md §3`. Publish/unpublish are synchronous internal
commands to Trade; acceptance, cancellation, expiry and completion are local Trade
transactions using conditional updates on `tradable_listings`. Trade emits
`ListingTradabilityChanged{version}` through its outbox; Listing applies when version increases.

## Risks
- Trade down ⇒ publish/unpublish fail (correct: reject rather than fake success, PRD T5).
- Projection lag ⇒ listing page may briefly show AVAILABLE after a reservation; offers and
  acceptance still validate against Trade.
