# Original build and migration inventory

Inspect the sources at `9993a57` in a clean worktree. Use JDK 21, the Maven
wrapper, Docker and Node.js 22 or later. Ordinary verification includes `OutboxMqIT`. The
extended lost-acknowledgment scenario requires the `concurrency-mq` profile. Isolate fixed test ports and use only
disposable stores. Keep this reference even when the original files are retired.

```sh
umask 022
./mvnw -B -DskipTests package
./mvnw -B verify
python3 -m unittest discover -s deploy/tests -p 'test_*.py'
node scripts/tests/i18n-keys.mjs
node --test scripts/tests/client.test.mjs
node scripts/tests/photos.test.mjs
npm install --ignore-scripts --no-audit --no-save --package-lock=false --prefix target/contract-tools ajv@8.17.1 ajv-formats@3.0.1 yaml@2.8.1
node docs/contracts/tests/trade-cases.cjs
```

The 92 trade contract assertions cover schema and structure. Default verification
does not run every experiment. The default `OutboxMqIT` test stops its own broker,
checks the pending row, restarts the broker and advances a retry. Its assertions
cover delivery and trace propagation through the old projection. The accelerated
retry cannot establish a recovery percentile.

## Disposition by area

| Original area | Preserve and retest | Replace or retire |
| --- | --- | --- |
| Parent POM, gateway and compat | Dependency compatibility, bounded failures, request IDs and private health routes | Gateway process, Nacos discovery, separate compatibility module, internal service tokens and multiple entry points |
| Common and user | Password hashing, JWT validation, revocation, tracing, errors and unavailable-dependency cases | Remote key lookup and browser token persistence. Test cookie rotation, CSRF and cross-tab logout in app |
| Listing CRUD and photos | Ownership, upload limits, JPEG sanitization, idempotency and garbage collection races | Public disk paths, inconsistent photo limits and single-version cleanup. Require 1–9 private images and reference-aware retention |
| Listing detail cache | Reproduce stale refill and invalidation races | Local Caffeine layer and subscription. Verify current access on every Redis hit |
| Trade and expiry | Contention fixtures, duplicate requests, retry and outage scenarios | Tradability projection, internal HTTP, payment simulation, refunds and handover commands. Enforce strict deadlines and mutual completion |
| Search | Filter, distance, pagination and query plan experiments | Elasticsearch, Debezium and six-suburb sample as coverage. Test PostgreSQL bilingual search and licensed distance data |
| Web and operations | Client error behavior, translations, image checks, TLS, forwarded headers, resource limits and rollback fixtures | Stale payment text, public uploads, gateway routing, three databases, old topics, dashboards and service images |

## Counterexamples to preserve

- `PhotoUploadTests.validUploadWritesSanitisedFilesAndARegistryRow` expects
  mode 0644. A restrictive 077 mask produced 0600 on the baseline. The same
  test passed with 022. Keep that failure for reproduction. The new access
  boundary requires private storage and explicit authorization for each signature.
- `ListingCrudTests.ownershipAndPublicVisibilityHoldForEveryProjectionState`
  permits anonymous detail reads for reserved and sold items. Test denial to
  strangers, including direct image requests and expired frozen offers.
- `TradeFlowTests.paidCancellationAfterOneConfirmationRefundsOnceAndReleases`
  permits cancellation after one confirmation. Reject it after the first
  completion report in v1.0.
- `ExpiryMapper` and `TradeExecution` use strict comparisons that miss equality.
  Test exactly at the deadline and acquire a lock across it. A scan limited to
  one batch of 100 per minute per instance cannot clear 990 simultaneous
  expirations within 90 seconds. Measure multi-page scans with T05.

The original deployment and data stay untouched. Recreate the old build from
its commit for comparison. Keep replacement coverage for each retained invariant
before removing its old tests. Use synthetic data and separate namespaces for
new installations, broker groups, caches and private storage.

## T09 retirement audit

Trace the final disposition of each fixture, sample dataset, Flyway migration,
environment variable, workflow, API, error code and event definition. Compare
the dependency tree with the packaged application. Distinguish direct use from
a library retained transitively by an active component. Keep required third-party
notices. Check startup entry points, monitoring, credentials, object keys,
consumer groups, cache namespaces and public routing on an isolated installation.
