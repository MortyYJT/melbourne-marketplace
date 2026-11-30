# Development Workflow (GPT via Codex for every AI role)

Status: active. Routing updated 2026-12-01. Decision record:
`docs/adr/ADR-000-agent-pipeline.md` (see its dated routing amendment).
Earlier mixed-engine assignments are historical; this workflow governs current dispatch.

## Roles

| Role | Runs as | Responsibility |
|---|---|---|
| Lead | GPT via Codex (Cindy Orca lead session) | Architecture, contracts, task breakdown, dispatch, merge decision |
| Developer workers `dev1..devN` | GPT via Codex (Orca worker, own git worktree) | Implementation, tests, fixes, docs, learning notes |
| Reviewer | GPT via Codex (separate Orca reviewer session) | Independent review of a task branch; verdict PASS / REWORK with findings |
| Product Owner | MortyYJT | Product direction, irreversible decisions, MVP acceptance |

Every AI role, including replacement and recovery sessions, must use GPT through the
Codex engine. Independence means a separate reviewer session that did not implement the
change; it does not require another model provider. Never route review or lead work to a
different engine when Codex is unavailable.

## Why not a custom scheduler daemon

The host app (Cindy) already provides persistent GPT/Codex sessions, per-worker git
worktrees, automatic result report-back to the lead, and heartbeat schedules that can wake
the lead session. Rebuilding those around `codex exec` would duplicate them. What the host
does **not** provide is a durable task ledger with our state machine, so that is the only
piece we build:
`agent-taskboard` (Python + SQLite, project-independent, see below).

## Task lifecycle

```
PENDING --deps met--> READY --dispatch--> DEVELOPING --worker reports--> TESTING
TESTING --gate fails--> REWORK --> DEVELOPING
TESTING --gate passes--> REVIEWING --PASS--> COMPLETED --merge to main--> MERGED
REVIEWING --REWORK--> REWORK
any --quota with known reset time--> QUOTA_WAIT
any --quota reset time unknown / needs owner / unrecoverable--> BLOCKED
QUOTA_WAIT / BLOCKED --pause resolved; tb resume--> saved active state
```

- `TESTING` is run by the lead in the task worktree with the task's verification command
  (deterministic; do not trust the worker's own claim).
- Rework limit: 3. On the 3rd failed review the lead re-analyses the task (split it, change
  approach, or fix the contract) instead of resending the same instruction.
- Every state change is written to the ledger with a note. Agent conversation is never the only
  record of progress.

## Ledger (`agent-taskboard`)

Location: `~/Projects/agent-taskboard` (separate repo, reusable by other projects).
DB: `<project>/.taskboard/tasks.db` (git-ignored; the ROADMAP is the human-readable plan).

Records per task: id, title, goal, acceptance, deps, allowed paths, branch, worktree, worker
label/session id, state, progress note, test result, review verdict and findings, rework count,
block reason, resume_at, deliverables, timestamps; plus an append-only event table.

Commands: `tb add`, `tb list`, `tb show`, `tb ready` (deps satisfied), `tb move`, `tb log`,
`tb wait-quota --until ... --kind ...`, `tb resume`,
`tb due` (tasks whose quota deadline passed / stalled), `tb export`.

The installed CLI requires both `--until` (a timestamp with timezone) and `--kind`
(`five_hour`, `weekly`, or `unknown`) for `wait-quota`. Plain
`tb move TASK-ID QUOTA_WAIT` is rejected. `tb move TASK-ID BLOCKED --note 'reason'`
is supported without a deadline and stores the reason plus the saved active state.

## Failure handling

| Failure | Detection | Action |
|---|---|---|
| GPT/Codex 5-hour limit (any role) | Actual usage-limit report | Wait; do not use a reset card. Use `QUOTA_WAIT` with the reported reset time, or `BLOCKED` if unknown |
| GPT/Codex weekly quota nearly exhausted (any role) | Actual weekly quota evidence | Optionally use an existing, authorized official reset card only through an actually supported operation; otherwise wait. No purchases, invented capability, or engine fallback |
| Quota reset time missing | Usage-limit message has no usable reset time | `tb move TASK-ID BLOCKED --note 'Quota reset time unknown; ...'`; preserve prior state and recovery context. No invented deadline; explicit follow-up required |
| Network error / process crash | Worker turn ends with error, no report | Retry same message up to 3 times with backoff, using GPT via Codex |
| Context exhausted | Worker reports context limit | Archive worker, start a fresh GPT/Codex worker on the same branch with a handoff summary |
| Auth expired | Auth error text | `BLOCKED` + notify owner (needs login) |
| Build/test failure | Lead's gate run | `REWORK` to same worker with the failing output |
| Merge conflict | `git merge` fails | Worker rebases its branch on `main` and re-runs the gate |
| Lead session interrupted / reboot | — | Resume a GPT/Codex lead from ledger + `git worktree list` + `note/handoff.md`; preserve any pending quota wait |

### Quota recovery and reset cards

The same policy applies to lead, developer, reviewer and replacement sessions. A 5-hour
limit always waits; never spend a reset card on it. Only when the weekly quota is nearly
exhausted may an existing, authorized official reset card optionally be used, and only
if an actual supported official operation is available. Check current capability before
acting; historical CLI observations are not proof of current availability. Never buy a
card, simulate redemption, invent an operation, or assume quota was restored. If the
card or operation is unavailable, or redemption fails, wait. Record any actual operation
receipt and confirm available quota before resuming.

Do not change engine, provider, or GPT model to bypass a quota limit. Recovery and any
replacement session remain GPT via Codex. Preserve the affected session, branch/worktree,
pending verification/review and previous state; recovery does not turn an unfinished
review into PASS. If the lead is limited, its next heartbeat or manual recovery must use
GPT via Codex under the same policy.

### Missing reset time: durable pause without a deadline

Use the shared project ledger (`TB_DB` or global `tb --db`), not a separate database in
a worker worktree. `wait-quota` cannot represent an unknown reset time because `--until`
is mandatory. Do not supply a guessed time, use `move ... QUOTA_WAIT`, or edit SQLite
directly. Instead use the supported `BLOCKED` state with a reason.

Example for a task paused during review (replace TASK-ID and use its actual current
state for `--expect`; include its session/branch context in the note or metadata):

```sh
tb move TASK-ID BLOCKED --expect REVIEWING --note 'Quota reset time unknown; review pending; waiting for reliable quota information'
tb show TASK-ID
tb log TASK-ID
```

This stores `block_reason`, preserves the active `prev_state` and records an audit event
without `resume_at`. `tb due` does not include BLOCKED tasks, so report the pause to the
lead/owner and arrange explicit follow-up; the normal due heartbeat will not wake it.
Inspect these pauses with `tb list --state BLOCKED` during manual recovery.

Once a reliable reset time is supplied, call
`tb wait-quota TASK-ID --until TIMESTAMP --kind KIND`, replacing TIMESTAMP with the
actual timezone-qualified reset time and KIND with `five_hour`, `weekly` or `unknown`.
Switching BLOCKED to QUOTA_WAIT preserves the saved active state and clears the old block reason; audit history keeps the note.
If quota is already available (after reset or a policy-compliant, confirmed official
card operation), call `tb resume TASK-ID` directly. Otherwise wait; after the deadline,
confirm quota is available before `tb resume TASK-ID`. The CLI does not enforce that
availability check. Resume restores the saved state and clears pause metadata; it does
not dispatch, approve a review or merge. Continue the pending work with GPT via Codex.

Heartbeat: a Cindy schedule bound to the lead session, every 45 min, with a zero-token pre-run
check (`tb due`) so the lead is only woken when a quota wait has ended or a task has stalled.

## Parallelism

Start with 2 developer workers. Only tasks with disjoint `allowed paths` run in parallel.
Cross-service API/event contracts are merged to `main` before dependent tasks start.

## Quality gate before merge

1. `./mvnw -q verify` (or the task-specific command) green in the task worktree
2. Contract check (OpenAPI / event schema files unchanged or intentionally versioned)
3. Independent GPT/Codex reviewer verdict PASS, no unresolved high-severity finding
4. Learning notes present in the worker report and committed under `docs/learning/` when the
   task closes a topic
5. Ledger state matches git (branch merged ⇒ MERGED)

## Operator commands (for the owner)

- Progress: `tb list` in the project dir, or read `note/handoff.md`
- Pause: pause the heartbeat schedule in Cindy and stop dispatching (tell the lead "pause")
- Resume: tell the GPT/Codex lead "resume"; it rebuilds state from the ledger, inspects
  `tb list --state BLOCKED`, and honors the quota/reset-card policy before resuming
- Logs: `tb log <task-id>`; worker transcripts in Cindy
