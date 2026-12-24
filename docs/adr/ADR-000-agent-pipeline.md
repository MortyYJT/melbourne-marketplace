# ADR-000: Persistent sessions and a local task ledger

Accepted on 2026-12-25 for the v1.0 rebuild. This decision supersedes the earlier
routing amendments preserved at `9993a57`.

## Decision

Use three persistent Codex sessions in Cindy Orca. The lead controls contracts
and integration. A developer and a separate reviewer use independent worktrees.
One person or session implementing and certifying the same change could miss
the same failure twice. The reviewer derives counterexamples from product rules
before reading the developer's test results.

Worker completion wakes the lead. SQLite retains task dependencies, commits,
verdicts and recovery context across restarts. A scheduled check catches missed
handoffs and expiring quota waits. The [workflow](../DEVELOPMENT_WORKFLOW.md)
defines the gates and recovery steps.

## Consequences

The lead can progress independent work while a PR waits for CI. Dependent changes
must be tested on the integrated base. A passing run on a superseded commit
cannot authorize a merge. Session identity, local paths, raw logs and design
materials stay outside Git. GitHub holds reviewed changes and public evidence
summaries only.
