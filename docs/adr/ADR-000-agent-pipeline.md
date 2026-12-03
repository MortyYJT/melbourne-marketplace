# ADR-000 Agent pipeline: host orchestration + SQLite ledger

Status: accepted (2026-11-30); original mixed-engine routing restored 2026-12-01.

## Active amendment: Claude Code developers (2026-12-03)

The owner moved developer workers `dev1`/`dev3` from Codex (GPT) to Claude Code (Opus 5.5).
The same Orca worker sessions, worktrees, branches and ledger continue; only the engine
changed. Lead and reviewer stay on Claude Code. The reviewer remains a separate session from
the implementer. Codex quota rules below apply only if Codex is used again.

## Previous amendment: restore original routing (2026-12-01)

The owner reports Claude is available again. Restore the original Cindy Orca roles:
Claude Code lead, Codex (GPT) developer workers in their own worktrees, and a Claude
Code reviewer in a separate session from the implementer. This supersedes the GPT-only
routing merged in `59f400c` (`66fa44a`, `c4f7384`, `2f527e7`).

Keep the quota safeguards: any role's 5-hour limit waits for reset. Codex may itself
apply an existing, authorized official reset card only near weekly exhaustion through
a supported official action; otherwise wait. No purchases or invented capability.
Quota pauses affect only nonterminal pending work; MERGED stays terminal. Only the same
quota incident permits BLOCKED-to-QUOTA_WAIT. Preserve unrelated blockers/approvals and
record added quota context through `tb set ... progress=...`; quota recovery does not
make unfinished review PASS. Operational details remain in `docs/DEVELOPMENT_WORKFLOW.md`.

## Historical GPT-only amendment (2026-12-01)

The following records the superseded GPT-only period, not current routing or recovery
instructions. Its engine restrictions no longer apply.

All active AI roles now use GPT via Codex in Cindy Orca: lead, developer workers,
independent reviewer, and recovery/replacement sessions. Review independence requires
a separate session from the implementer, not a different engine. A 5-hour quota limit
waits without a reset card. Only near weekly quota exhaustion may an existing,
authorized official reset card optionally be used through an actually supported
operation; no purchases or invented capability. Otherwise wait. Never switch engine,
provider, or GPT model to bypass a limit. Preserve pending work and reviews, and
confirm available quota before resuming.

Quota pauses apply only to affected nonterminal tasks doing or awaiting work; MERGED
stays terminal. Check `tb show` and `tb log` first. For eligible work without an unrelated
blocker, use `tb wait-quota --until ... --kind ...` only with a real reset time; an unknown
time uses `tb move TASK-ID BLOCKED --note 'Quota reset time unknown; ...'` without a
fabricated deadline. BLOCKED needs explicit follow-up (`tb due` excludes it).
BLOCKED may enter QUOTA_WAIT only for the same quota incident and no other blocker.
Resume quota-only work with `tb resume TASK-ID` only when quota is confirmed available
and no unrelated blocker remains; recover with GPT via Codex.

An unrelated existing blocker retains its state, reason and approval requirement.
Append quota/recovery context separately through `tb set TASK-ID progress=...`,
retaining existing progress; do not call `wait-quota` or `resume` for that extra incident.
Quota recovery cannot release owner approval or an unrelated blocker.

This supersedes only the original mixed-engine routing and reset-card recovery
guidance; host orchestration plus the SQLite ledger remains the decision. Current
operating instructions are in `docs/DEVELOPMENT_WORKFLOW.md`. The original context,
options and observations below are preserved as historical evidence.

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
