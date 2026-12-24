# Development workflow

## Roles and handoff

Cindy Orca hosts one Codex lead, one Codex developer and an independent Codex
reviewer. Give each a separate Git worktree. Keep these responsibilities during
recovery and replacement.

| Session | Responsibilities |
| --- | --- |
| Lead | Own contracts, define scope and acceptance, dispatch work, run local gates, decide findings and integrate PRs |
| Developer | Write a failing test, demonstrate the failure, implement, verify and fix |
| Reviewer | Derive independent counterexamples, reproduce on the specified SHA, inspect the diff and add acceptance tests only |

Each assignment identifies a task, starting SHA, allowed paths, applicable rules,
verification commands and evidence directory. Send results to the lead on completion.
Run independent work in parallel. Keep dependent integration behind its prerequisite
gates. Keep work on a new branch if an existing PR is awaiting checks.

## Task history

Use the existing SQLite taskboard with a separate database and the V10- prefix.
From the primary checkout set the following variable before using any worktree.

```sh
export TB_DB="$PWD/.taskboard/v1-local/tasks.db"
tb list
tb ready
tb show TASK-ID
tb log TASK-ID
```

Record a reason for each transition. Move through PENDING, READY, DEVELOPING,
TESTING, REVIEWING, COMPLETED and MERGED. Record the branch, worktree, session,
progress, exact checks, evidence paths and review verdict. The lead runs the
verification gate at TESTING. A failed gate or review returns to REWORK. After
three rounds reassess the cause, scope and test design before dispatching again.
MERGED is terminal. Record it only after confirming the change on remote main.

## Review and integration

1. Use isolated infrastructure and synthetic data. Exercise PostgreSQL, Redis and
   RocketMQ with real components where applicable. Keep demos separate from load
   tests. Use a captured test mailbox. Avoid credentials and personal data in logs.
2. On JDK 21 run `./mvnw -B verify` and the applicable web, deployment fixture
   and [contract checks](contracts/README.md). Check the current CI workflow for
   exact commands. Preserve initial failures, seeds, environment, skipped cases
   and database reconciliation. Record the tested SHA and expected outcome.
3. The reviewer runs key scenarios independently on that SHA and reports PASS or
   REWORK with reproduction steps. P0 and P1 block until independently verified
   fixes or evidence disproves the finding. Record lead decisions for P2 and P3.
4. Only the lead pushes scoped task branches and creates or updates PRs in
   `MortyYJT/melbourne-marketplace`. Check the target repository, main base,
   latest base and head SHAs, authors and diff. Do not publish local notes or logs.
   Recheck changed code and its integration with the latest base.
   Verify the author and committer of every task commit. Also verify the
   identity that the hosting service will use for any generated commits.
   Local Git settings do not control that identity. If the required
   pseudonym and no-reply address cannot be guaranteed, leave the PR
   unmerged and continue local verification.
5. Require independent PASS, local acceptance, successful required CI including
   the PR workflow, and all repository rules. Merge only this task's PR into
   main with the expected head SHA. Never force push, push main directly or
   override checks. Verify the remote merge before advancing the ledger.

## Recovery

Worker reports normally trigger follow-up. A silent check bound to the lead runs
every 20 minutes. Its preflight skips routine rounds. Inspect overdue work,
missed dispatches, pending integration and due quota waits. Verify the current
session, ledger, queue and Git state before resending anything. Pause the check
once all six stages have passed acceptance.

- Retry a network error at most three times with backoff. Check ambiguous writes
  before retrying. Continue independent work during permission or CI blockers.
- Wait for quota recovery without switching providers or buying capacity. Inspect
  `tb show` and `tb log` first. Pause only affected, nonterminal work. Use
  `tb wait-quota TASK-ID --until TIMESTAMP --kind five_hour` with the reported
  time including timezone and the actual kind (five_hour, weekly or unknown).
  Without a reliable time, use `tb move TASK-ID BLOCKED --note 'Quota reset unknown'`.
  Only the same quota incident can move from BLOCKED to QUOTA_WAIT.
- Preserve unrelated blockers, their reasons and required approvals. Append quota
  details using `tb set TASK-ID progress=...`. Use `tb resume` for a quota pause
  only after confirming availability and absence of other blockers. Resume the
  interrupted step, including any outstanding review.
- Save a local brief for each stage with capability, residual gaps, a failure and
  replay, an API-to-data trace, measured counts, limitations and rollback scope.
  Never label unexecuted checks as passing. Escalate only decisions requiring
  the owner. Deployment, real database changes, external mail, paid services
  and resume changes are outside this workflow.
