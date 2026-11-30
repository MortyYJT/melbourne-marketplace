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
any --quota/usage limit--> QUOTA_WAIT --resume_at reached--> previous state
any --needs owner / unrecoverable--> BLOCKED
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
`tb wait-quota --until`, `tb due` (tasks whose quota wait ended / stalled), `tb export`.

## Failure handling

| Failure | Detection | Action |
|---|---|---|
| GPT/Codex quota limit (lead, developer or reviewer; 5-hour or weekly) | Role reports usage-limit error text | Record `QUOTA_WAIT`, previous state and `resume_at` from the message; wait for reset, then resume the same GPT/Codex session. Never fall back to another engine |
| Quota reset time missing | Usage-limit message has no usable reset time | Keep `QUOTA_WAIT` pending reliable quota/reset information; do not invent a resume time or switch engines |
| Network error / process crash | Worker turn ends with error, no report | Retry same message up to 3 times with backoff, using GPT via Codex |
| Context exhausted | Worker reports context limit | Archive worker, start a fresh GPT/Codex worker on the same branch with a handoff summary |
| Auth expired | Auth error text | `BLOCKED` + notify owner (needs login) |
| Build/test failure | Lead's gate run | `REWORK` to same worker with the failing output |
| Merge conflict | `git merge` fails | Worker rebases its branch on `main` and re-runs the gate |
| Lead session interrupted / reboot | — | Resume a GPT/Codex lead from ledger + `git worktree list` + `note/handoff.md`; preserve any pending quota wait |

Quota recovery is wait-and-resume, including when the lead or reviewer is limited.
Record the affected session, branch/worktree, pending verification/review and previous
state so recovery does not lose work or treat an unfinished review as PASS. Resume only
after the reset time and available quota permit it; if still limited, keep waiting.
Do not bypass a quota wait by changing engine, provider, or GPT model. A replacement
session also uses GPT via Codex and respects the same wait. For a limited lead, the next
heartbeat or manual resume must restore that GPT/Codex lead rather than recruit another
engine. Historical reset-card CLI checks are evidence, not the active recovery procedure.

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
- Resume: tell the GPT/Codex lead "resume"; it rebuilds state from the ledger and honors pending quota waits
- Logs: `tb log <task-id>`; worker transcripts in Cindy
