# AGENTS.md — rules for coding agents

This repository is a Java backend for a local second-hand marketplace. The owner (`MortyYJT`) must be able
to read and explain every line. Write code a strong junior engineer can follow.

## Active agent routing
- Cindy Orca runs a persistent Codex lead, one Codex developer and one independent
  Codex reviewer. Each uses a separate worktree. Recovery keeps these roles.
- The lead owns contracts, dispatch, local verification, severity decisions and PRs.
  The developer implements, tests and fixes. The reviewer independently tests the
  named commit, builds counterexamples and may add acceptance tests only.
- P0 and P1 findings block merge until fixed and independently retested or disproved
  with evidence. The lead records a disposition for P2 and P3.
- Wait for quota recovery. Do not buy capacity or change providers.
- Apply quota pauses only to affected nonterminal tasks doing or awaiting work.
  MERGED stays terminal. For eligible work, record a known reset time with
  `tb wait-quota --until ... --kind ...`; an unknown time uses
  `tb move ... BLOCKED --note ...` with a quota reason instead.
- BLOCKED may enter QUOTA_WAIT only for the same quota incident, with no unrelated
  blocker. Preserve an unrelated blocker's state, reason and approval requirement;
  append quota context separately using `tb set ... progress=...`. Do not use
  `wait-quota` or `resume` to release it. Resume a quota-only pause only after quota
  is available and no other blocker remains; consult `tb show` and `tb log` first.
- Follow [the development workflow](docs/DEVELOPMENT_WORKFLOW.md) for dispatch and recovery.

## Source of truth
- Product rules and the explicit P6 assumption are in [the PRD](docs/PRD.md).
- Use [the architecture](docs/ARCHITECTURE.md) and [roadmap](docs/ROADMAP.md).
- [Versioned contracts](docs/contracts/v1/) define the new HTTP and event shapes.
  Earlier service contracts cover the baseline at `9993a57` only.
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
- Core paths (PostgreSQL, Redis, RocketMQ) are tested against real components with Testcontainers,
  not mocks only.
- Before you report done, run the verification command(s) given in the task and paste the real
  result. Never claim a test passed that you did not run. Never delete or weaken tests to pass.

## Git
- Work only on your task branch / worktree. Small, focused commits with clear messages.
- Commit author must be `MortyYJT <MortyYJT@users.noreply.github.com>`. Never write a real name.
- Never commit secrets, `.env` files, or absolute local paths.
- Only the lead pushes task branches and opens, updates or merges their PRs into
  `main`. Never push directly to `main`, force push or bypass branch rules.
- Keep local evidence and design handoffs private. This work excludes deployment,
  live data changes, external email, purchases and resume changes.

## Final report format (required)
End every task with:
1. What changed (files / modules)
2. Verification commands run and their actual results
3. Open risks or contract questions
