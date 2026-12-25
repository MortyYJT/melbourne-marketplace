# Changelog

Notable changes follow [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).
Release tags use `vMAJOR.MINOR.PATCH` and identify source commits independently
of the Maven artifact version.

## [Unreleased]

## [1.1.0] - 2026-12-26

### Changed
- Adopted the red two-way shopping bag, consistent light and dark controls,
  and shared price labels across the catalog, gallery and listing editor.
- Updated the personal center, contact settings, collections and trade navigation.
- Kept tabs and filters in place while results change. Photo changes, favorites,
  trade progress and dialogs respect reduced motion.

### Fixed
- Switching read status preserves the inbox category. Slower responses cannot
  overwrite a later selection.
- Search and pagination return to the first result. Rapid theme changes no
  longer leave an unhandled transition error.

### Compatibility
- No schema changes since v1.0.0. External email delivery remains disabled by default.

## [1.0.0] - 2026-12-25

### Added
- Released the Java 21 application and Chinese desktop storefront with
  40 labeled examples, listing photo management, offers, reservations and inbox links.

## [0.14.1] - 2026-12-06

### Fixed
- A listing detail read no longer returns HTTP 500 when Redis evicts (allkeys-lru) or expires the
  Redisson rebuild-lock key between the ownership check and `unlock()`; the best-effort unlock also
  ignores `IllegalMonitorStateException` (found by the resume re-measurement round 2).

### Added
- Resume re-measurement write-ups `docs/experiments/resume-remeasure.md` and `resume-remeasure-2.md` with
  results, opt-in harnesses (listing profiles `t3-throughput`, `t3-http`; T4/T5 knobs) and
  `scripts/resume-remeasure.sh`. No runtime change.

## [0.14.0] - 2026-12-06

### Added
- Site mark and icons (M6-04, owner choice): a flat price tag in the text colour replaces the black "M" box;
  `icons/favicon.svg` switches between the light and dark ink, plus 32 px PNG, Apple touch icon, 192/512 px
  icons and a web app manifest (`scripts/make-icons.mjs` renders the PNGs).
- Site-wide motion with one rule set (transform and opacity only, `--motion-*` tokens, nothing under
  reduced motion): 1 px press on buttons, chips and cards, a small photo zoom on card hover, page changes
  through the View Transitions API (fade-in fallback), menu fade in and out (inert while closing), toast
  fade-out, a transform-based skeleton sweep, gallery photo fade. `scripts/tests/motion-css.mjs` checks it.
- Real photos for the sample listings: 22 Unsplash photos (licence and sources in
  `docs/design/m6-04/photo-sources.md`) processed to the M6-02 limits, used by the local seeder, the
  screenshot scripts and, once, on the live site (`scripts/m6-04-sample-photos.py`).
- Front-end research of mature marketplaces with a prototype (`docs/design/research/`).

### Changed
- Home heading: 「同城二手，当面交易」 with three deal rules (本地自取 · 钱款直接付给卖家 · 本站不收任何费用),
  also shown on phones.
- Hover tones and focus rings change instantly (no colour transitions).
- nginx revalidates `.json` and `.png` site files like the other site files.

## [0.13.0] - 2026-12-05

### Added
- Listing photos (M6-02, ADR-013): up to 6 photos per listing in the sell form, compressed in the browser
  (long edge 1600 px, about 300 KB, plus a 400 px thumbnail, EXIF orientation applied), uploaded with
  progress; gallery on the listing page and thumbnails on cards. `POST /api/v1/photos` (contract 1.1.0)
  accepts JPEG only and rewrites it without metadata (EXIF/GPS, XMP, ICC, comments, trailing bytes) after
  a marker-level structure check; it never decodes pixels. Photos live in the `photo-data` volume and are
  served read-only by nginx at `/photos/` (immutable, nosniff, sandbox CSP). Caps: 300 MiB total, 100
  photos and 30 MiB per seller, 1.5 GiB free-space floor; hourly GC of unreferenced photos. Gateway
  `upload` rate tier, classified on decoded path segments (also fixes percent-encoded auth paths).

### Changed
- CI reliability: the Maven wrapper download is retried and cached, Maven resolver retries are set in
  `.mvn/maven.config`, jobs have timeouts, and CI runs only on pushes to `main`, pull requests and manual
  dispatch (feature branches are verified locally with `./mvnw -B verify`).
- Tests no longer assert on wall-clock time: the listing breaker tests start inside one Sentinel window,
  held fake backends replace sleeps, and the gateway limiter skip window runs on a manual clock.

## [0.12.0] - 2026-12-05

### Changed
- The site reads as a normally used marketplace: sample badges, banner and notes, the `[Sample] ` marker
  handling, and every "simulated"/portfolio wording are gone. The footer is a plain product footer.
- Payment step: the system takes no money. The buyer pays the seller directly (in person or by transfer)
  and taps "Mark as paid" (确认已付款); status labels and next-step texts say so, and cancelling after
  payment says the money is settled between buyer and seller (no refund by the site). API paths unchanged.
- `scripts/seed-samples.py` is replaced by `scripts/seed-dev-data.py`, a local-only dev seeder (refuses
  non-localhost URLs, no marker). `design-screens.mjs` uses it.

### Removed
- The About page (`about.html`, `about.js`, `status.js`, `app/project.js`), its header link and strings;
  `/about.html` now answers 404.
- `docs/learning/` (learning notes); links in the README and docs point to the experiment write-ups.

## [0.11.0] - 2026-12-05

### Changed
- Product front end (M6-01): the marketplace is the home page (`/`), in Chinese by default with an English
  switch; the project page moved to `/about.html`. Browse, listing detail, make an offer, sell/edit/publish,
  my listings, my offers and trades (accept, decline, withdraw, simulated payment, handover, cancel).
  Silent token refresh shared across tabs, live trade status, mobile layout, neutral light/dark design.
- `/demo.html`, `demo.js`, `demo.css` and the Host Grotesk web font are removed.

## [0.10.0] - 2026-12-04

### Changed
- MyBatis type handlers live in a dedicated `.mybatis` package per service, and only that
  package is scanned at startup (previously the whole service package). No behaviour change.

### Added
- T1 benchmark round and T2 round 2 (local): 10,000 competing requests per run on two Trade
  instances; 100,000 outbox events and nine fault types plus FAILED/DLQ replay, all reconciled
  ([docs/experiments/t1-t2-round2.md](docs/experiments/t1-t2-round2.md)).
- T5 governance experiments and the T4 search comparison, with a cross-topic report
  ([docs/REPORT.md](docs/REPORT.md)).

### Fixed
- CI: search index administration gets its own timeout; CDC calls under the rebuild write
  pause are bounded; a flaky CDC offset test now checks the real invariant.

## [0.9.0] - 2026-12-03

### Fixed
- A slow but healthy Trade no longer trips the Listing→Trade circuit breaker: the breaker now
  opens only on failures (timeouts and errors). Measured locally, publish success during a
  1.2 s Trade slowdown rose from 18.8% to 67.7%.
- When the database is temporarily unavailable (connection-pool or statement timeout), services
  answer 503 with `Retry-After: 1` and log one line, instead of 500 with a stack trace.
- If the gateway's limiter Redis hangs, the gateway skips it for 1 s after a failure and then
  lets a single request probe it, instead of making every request wait up to 200 ms.
- JVM Metaspace cap raised from 96 MiB to 128 MiB; Listing had reached 94% of the old cap.

### Changed
- Architecture overview and README describe what actually runs on the server versus locally.

## [0.8.0] - 2026-12-03

### Added
- Traffic governance ([ADR-012](docs/adr/ADR-012-traffic-governance.md)): gateway token buckets
  per client IP, per user and for login/register, answering 429 with `Retry-After`; local
  per-gateway caps for auth, reads and writes; per-listing limits on hot detail reads and offer
  submissions.
- Listing→Trade calls run behind a concurrency limit and a circuit breaker. When Trade is slow
  or down, publish/unpublish answer 503 and a retry with the same idempotency key resends the
  identical command.

### Changed
- The gateway sees the real client IP: nginx trusts `X-Forwarded-For` only from the edge proxy
  network and forwards a single value.
- Every upstream call has a timeout inside a 10 s request budget; no new HTTP retries.
- If the limiter Redis is down or hung, requests are admitted; the gateway's Redis command
  queues are bounded so a hung Redis cannot exhaust its memory.
- JVM container logs on the server rotate at 3 × 10 MB.

## [0.7.0] - 2026-12-03

### Added
- Listing detail cache: per-instance Caffeine L1 (1 s) over a version-fenced Redis L2 (4–5 s).
  Every listing write advances an internal revision; stale reads cannot refill the cache, and
  every instance drops its copy via Redis pub/sub ([ADR-010](docs/adr/ADR-010-listing-cache.md)).
- Observability: opt-in OpenTelemetry tracing that follows a trade through the outbox and
  RocketMQ, private Prometheus metrics, local Grafana/Jaeger stack and a JFR recipe
  ([docs/ops/OBSERVABILITY.md](docs/ops/OBSERVABILITY.md)). Tracing stays off on the server.

### Changed
- If cache-redis is slow or down, listing reads fall back to the database without queueing.

## [0.6.0] - 2026-12-02

### Added
- Browser demo at `/demo.html`: browse/filter listings, manage own listings, offers and trades
  (simulated payment, handover, cancel) over the public APIs.
- `scripts/dev-up.sh` one-command local stack and `scripts/e2e.sh` trade-loop E2E.
- RocketMQ expiry consumer with a Trade inbox (the 60 s scan remains the fallback).

### Changed
- API responses through nginx are always `Cache-Control: no-store`.

## [0.5.0] - 2026-12-02

### Added
- Trade loop: offers (submit/accept/reject/withdraw), simulated payment, two-sided handover
  confirmation, cancellation with simulated refund, and payment-timeout expiry (60 s DB scan).
- Trade schema with transactional outbox; RocketMQ publisher and Listing inbox, so listing pages
  reflect reservations and sales.
- RocketMQ NameServer and broker on the server (digest-pinned, internal only, topics created on
  deploy).

## [0.4.0] - 2026-12-02

### Added
- Public listing detail cache (5 s cache-aside) on a separate, disposable `cache-redis`, so
  cache pressure cannot block the auth denylist Redis.
- Read-path baseline (`docs/benchmarks/m2-04-read-baseline.md`) and a partial index for
  public price ordering.
- CI also runs the deployment script tests.

### Fixed
- Projection updates no longer overwrite a listing's `updatedAt`; the 503 detail states that the
  outcome is uncertain.

## [0.3.0] - 2026-12-02

### Added
- Listing publish/unpublish through the Trade internal API, plus the Trade stub.
- Deployed commit: `c6d9465`.

## [0.2.0] - 2026-12-02

### Added
- Listing contracts (listing and tradability APIs, tradability event schema).
- M2-02 listing CRUD, public listing reads and listing database provisioning.
- Deployed commit: `a32fbc5`.

## [0.1.0] - 2026-12-01

### Added
- M0 engineering foundation and M1 authentication stack: user accounts, JWTs,
  refresh rotation, logout revocation and gateway/resource-server authentication.
- First server deployment and correlated firewall errors.
- Deployed commit: `f238bfa`.

[Unreleased]: https://github.com/MortyYJT/melbourne-marketplace/compare/v1.1.0...HEAD
[1.1.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v1.0.0...v1.1.0
[1.0.0]: https://github.com/MortyYJT/melbourne-marketplace/releases/tag/v1.0.0
[0.13.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.12.0...v0.13.0
[0.12.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.11.0...v0.12.0
[0.11.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.10.0...v0.11.0
[0.10.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.9.0...v0.10.0
[0.9.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.8.0...v0.9.0
[0.8.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.7.0...v0.8.0
[0.7.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.6.0...v0.7.0
[0.6.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.5.0...v0.6.0
[0.5.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/MortyYJT/melbourne-marketplace/tree/v0.1.0
