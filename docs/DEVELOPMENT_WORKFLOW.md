# Development Workflow (Claude lead + Claude Code workers)

Status: active. Routing updated 2026-12-03: the owner moved developer workers from Codex (GPT)
to Claude Code (Opus 5.5); worker sessions, worktrees and the ledger are unchanged.
Earlier routing (2026-12-01): Decision record:
`docs/adr/ADR-000-agent-pipeline.md` (see the mixed-engine restoration amendment).
The GPT-only period on 2026-12-01 (merge `5a4639c`) is historical; the owner has restored
the original routing now that Claude is available again.

## Roles

| Role | Runs as | Responsibility |
|---|---|---|
| Lead | Claude Code session (Cindy Orca lead) | Architecture, contracts, task breakdown, dispatch, merge decision |
| Developer workers `dev1..devN` | Claude Code (Opus 5.5; Orca worker, own git worktree) | Implementation, tests, fixes, docs |
| Reviewer | Claude Code worker (separate session from the implementer) | Independent review of a task branch; verdict PASS / REWORK with findings |
| Product Owner | MortyYJT | Product direction, irreversible decisions, MVP acceptance |

Recovery and replacement sessions follow the role assignments above. Independent
review uses a separate session from the implementer.

## Why not a custom scheduler daemon

The host app (Cindy) already provides persistent Claude/Codex sessions, per-worker git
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
affected nonterminal work --quota with known reset time--> QUOTA_WAIT
affected nonterminal work --quota reset time unknown--> BLOCKED (quota-only)
BLOCKED (quota-only) --same incident; real reset time known--> QUOTA_WAIT
quota-only pause --quota available; no other blocker; tb resume--> saved active state
BLOCKED (unrelated reason) --quota context via tb set progress--> BLOCKED (unchanged)
MERGED is terminal; no quota transition or resume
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
These capabilities do not authorize changing unrelated blockers; apply the eligibility
rules below before any quota transition.

## Failure handling

| Failure | Detection | Action |
|---|---|---|
| 5-hour quota limit (any role) | Actual usage-limit report | Wait; do not use a reset card. Only for eligible affected work, use `QUOTA_WAIT` with the reported reset time or quota-only `BLOCKED` if unknown; preserve unrelated blockers |
| Codex weekly quota nearly exhausted | Actual weekly quota evidence | Codex may itself apply an existing, authorized official reset card through a supported official action; otherwise wait. No purchases or invented capability |
| Quota reset time missing | Usage-limit message has no usable reset time | Only for eligible affected work, use `tb move TASK-ID BLOCKED --note 'Quota reset time unknown; ...'`; no invented deadline. For an unrelated existing blocker, keep it unchanged and append quota context through `tb set ... progress=...` |
| Network error / process crash | Worker turn ends with error, no report | Retry same message up to 3 times with backoff in the assigned role |
| Context exhausted | Worker reports context limit | Archive the session; start a fresh session for the same role/branch with a handoff summary |
| Auth expired | Auth error text | `BLOCKED` + notify owner (needs login) |
| Build/test failure | Lead's gate run | `REWORK` to same worker with the failing output |
| Merge conflict | `git merge` fails | Worker rebases its branch on `main` and re-runs the gate |
| Lead session interrupted / reboot | — | Resume a Claude Code lead from ledger + `git worktree list` + `note/handoff.md`; preserve any pending quota wait |

### Quota recovery and reset cards

For every role, a 5-hour limit waits for reset; do not spend a reset card.
Only when Codex's weekly quota is nearly exhausted may Codex itself apply an existing,
authorized official reset card through an actually supported official action. No purchases
or invented capability. If unavailable or unsuccessful, wait. Record the result and
confirm available quota before resuming.

Preserve the affected role/session, branch/worktree, pending verification/review and
previous state. Recovery does not turn an unfinished review into PASS; continue in the
assigned role.

### Quota-pause eligibility and unrelated blockers

Quota pauses apply only to affected nonterminal tasks doing or awaiting work. Check
`tb show TASK-ID` and `tb log TASK-ID` first: the quota incident must actually prevent
remaining task work (development, testing, review or a still-pending gated merge).
PENDING, READY, DEVELOPING, TESTING, REVIEWING, REWORK and COMPLETED are not a blanket
invitation to pause every task: record a pause only for work affected by that incident.
MERGED remains terminal; never move it to a pause state or resume it for quota recovery.

An existing quota-only BLOCKED task may enter QUOTA_WAIT only for the same quota
incident, after a real reset time becomes known, and only if no unrelated blocker exists.
Likewise, update an existing QUOTA_WAIT only for its same incident. If the reason or
incident identity is unclear, preserve the pause and investigate instead of resuming.

For an unrelated existing blocker, including owner approval, preserve its state,
`block_reason`, saved state, scheduling metadata and approval requirement. Do not call
`wait-quota`, `resume`, or another transition to record or recover from the additional
quota incident. Use the supported non-transition operation `tb set TASK-ID progress=...`
to append quota context separately, retaining the existing progress text. For example:

```sh
tb show TASK-ID
tb log TASK-ID
tb set TASK-ID 'progress=EXISTING PROGRESS TEXT; quota context: reset time unknown; owner approval still required'
```

Replace EXISTING PROGRESS TEXT with the current value, and record the affected session
and quota evidence. `set` writes an audit event without changing state or clearing the
block reason. When quota returns, update only that progress context to record recovery;
leave the unrelated blocker in place. Only its original resolution/approval process can
release it. Quota availability or an official reset-card receipt is never owner approval.
The CLI does not enforce this distinction; the lead must check it before every recovery.

### Missing reset time: durable pause without a deadline

Use the shared project ledger (`TB_DB` or global `tb --db`), not a separate database in
a worker worktree. `wait-quota` cannot represent an unknown reset time because `--until`
is mandatory. Do not supply a guessed time, use `move ... QUOTA_WAIT`, or edit SQLite
directly. For eligible affected work with no unrelated blocker, use the supported
`BLOCKED` state with a quota-only reason. An already unrelated BLOCKED task follows
the non-transition progress-note procedure above instead.

Example for eligible work currently REVIEWING with no unrelated blocker (replace TASK-ID
and use its actual current state for `--expect`; include the quota incident identity and
session/branch context in the note or metadata):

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
This BLOCKED-to-QUOTA_WAIT transition is only for the same quota incident with no other
blocker; it preserves the saved active state but clears the old block reason. Audit
history keeps the note, but history is not a substitute for preserving unrelated blockers.

For a quota-only pause, if quota is already available (after reset or a policy-compliant,
confirmed official card operation) and no other blocker remains, call
`tb resume TASK-ID`. Otherwise keep waiting. After a timed deadline, make the same quota
and blocker checks before resuming. The CLI does not enforce either check. Resume
restores the saved state and clears pause metadata; it does not dispatch, approve a
review or merge. Unrelated blockers must still follow their original approval process.
Continue the pending work in its assigned role.

Heartbeat: a Cindy schedule bound to the lead session, every 45 min, with a zero-token pre-run
check (`tb due`) so the lead is only woken when a quota wait has ended or a task has stalled.

## Parallelism

Start with 2 developer workers. Only tasks with disjoint `allowed paths` run in parallel.
Cross-service API/event contracts are merged to `main` before dependent tasks start.

## Quality gate before merge

GitHub Actions runs JDK 21 `./mvnw -B verify` and `python3 -m unittest discover -s deploy/tests -p 'test_*.py'` on every push to `main`, every pull request and on manual dispatch (`workflow_dispatch`); no secrets or opt-in `compat-mq` profile are required. Pushes to feature branches do not run CI, so run `./mvnw -B verify` locally before handing a branch over. Failed runs email the owner: do not use CI as a test bench, and trigger a manual run only after the local run is green.

Reliability rules for CI and tests:
- The Maven download is retried and cached (`~/.m2/wrapper`); `.mvn/maven.config` adds resolver retries. Jobs have a `timeout-minutes` so a hang cannot run for hours.
- Tests must not assert on wall-clock time. Hold a fake backend with a latch instead of a sleep, use a manual clock for time windows we own, and remember that Sentinel counts in fixed wall-clock windows (see `ListingGovernanceTests.withinOneBreakerWindow`). Waiting for an asynchronous condition with a generous bound is fine; an upper bound on elapsed time is not.

1. `./mvnw -q verify` (or the task-specific command) green in the task worktree
2. Contract check (OpenAPI / event schema files unchanged or intentionally versioned)
3. Independent Claude Code reviewer verdict PASS, no unresolved high-severity finding
4. Ledger state matches git (branch merged ⇒ MERGED)

## Operator commands (for the owner)

- Progress: `tb list` in the project dir, or read `note/handoff.md`
- Pause: pause the heartbeat schedule in Cindy and stop dispatching (tell the lead "pause")
- Resume: tell the Claude Code lead "resume"; it rebuilds state from the ledger, inspects
  `tb list --state BLOCKED`, and checks incident identity and unrelated approvals before
  resuming eligible quota-only work under the quota/reset-card policy
- Logs: `tb log <task-id>`; worker transcripts in Cindy
