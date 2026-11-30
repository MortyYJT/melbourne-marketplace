# AGENTS.md — rules for coding agents (Codex and others)

This repository is a learning-oriented Java backend project. The owner (`MortyYJT`) must be able
to read, explain and defend every line in a job interview. Write code a strong junior engineer
can follow.

## Source of truth
- Product requirements: `docs/PRD.md`
- Architecture and decisions: `docs/ARCHITECTURE.md`, `docs/adr/`
- Contracts: `docs/contracts/` (OpenAPI, event schemas, error codes)
- Task roadmap: `docs/ROADMAP.md`
- Your task message defines scope. Do not widen it. If the contract is wrong, stop and say so in
  your final report instead of silently changing it.

## Code style (important)
- **Do not write excessive defensive code.** No null checks for values that cannot be null, no
  try/catch that only logs and rethrows, no "just in case" fallbacks, no duplicate validation at
  every layer. Validate at the boundary (request DTO + Bean Validation, DB constraints) and trust
  internal calls. Let unexpected exceptions propagate to the global handler.
- Correctness comes from database constraints, conditional updates and clear state machines,
  not from piles of `if` statements.
- Prefer simple, explicit code over frameworks-on-frameworks. No speculative abstractions,
  no unused interfaces, no generic "BaseService" hierarchies.
- Code, identifiers, comments and docs in English. Comments explain *why*, not *what*.
- Money is `long` cents (AUD). Never `double`/`float` for money.
- Time stored as UTC (`timestamptz` / `Instant`).

## Process (TDD)
- Write the failing test first, watch it fail, then implement (red → green → refactor).
- Core paths (DB, Redis, MQ, ES) are tested against real components with Testcontainers,
  not mocks only.
- Before you report done, run the verification command(s) given in the task and paste the real
  result. Never claim a test passed that you did not run. Never delete or weaken tests to pass.

## Git
- Work only on your task branch / worktree. Small, focused commits with clear messages.
- Commit author must be `MortyYJT <MortyYJT@users.noreply.github.com>`. Never write a real name.
- Never commit secrets, `.env` files, or absolute local paths.
- Do not merge to `main`; the lead merges after review.

## Final report format (required)
End every task with:
1. What changed (files / modules)
2. Verification commands run and their actual results
3. Learning notes: entry points, call chain, key principle, trade-offs, 3 interview questions
   with short answers
4. Open risks or contract questions
