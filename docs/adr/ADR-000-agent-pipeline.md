# ADR-000 Agent pipeline: host orchestration + SQLite ledger

Status: accepted (2026-11-30)

## Context
The owner wants Claude (lead/reviewer) and Codex (developer) to run a mostly unattended
develop → test → review → rework → merge loop that survives interruptions and usage limits.

## Options
1. Custom Python daemon calling `codex exec` / `claude -p`, launchd-supervised, SQLite state.
2. Host orchestration (Cindy Orca: persistent Codex/Claude workers, own worktrees, automatic
   report-back, heartbeat schedules) + a small SQLite task ledger.

## Decision
Option 2. The host already does process supervision, session persistence, worktrees and
wake-ups; `claude` CLI is not installed locally, so option 1 would also need a new auth surface.
We build only the missing piece: `agent-taskboard` (project-independent repo) for durable task
state and history.

## Consequences
- Lead availability depends on the host app running; heartbeat schedule restarts work after
  host restarts.
- Codex reset cards: Codex CLI 0.171.0 has no command to apply them (checked `codex --help`).
  We do not automate them; on a usage limit the task goes to `QUOTA_WAIT` until the reset time.
- Verification: pipeline smoke test (TASK-000) must show dispatch, a rejected review, rework,
  merge, ledger recovery and a simulated quota wait.
