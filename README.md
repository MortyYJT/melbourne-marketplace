# Melbourne Marketplace

[![CI](https://github.com/MortyYJT/melbourne-marketplace/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/MortyYJT/melbourne-marketplace/actions/workflows/ci.yml)

The [v1.1.0 release](https://github.com/MortyYJT/melbourne-marketplace/releases/tag/v1.1.0) pairs a Chinese desktop storefront with a Java 21 API.
Melbourne students and residents can find nearby items, negotiate in AUD,
arrange a handover and confirm completion. Payment takes place offline.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/campus-market-dark.jpg">
  <img alt="Campus marketplace with fictional items" src="docs/screenshots/campus-market.jpg">
</picture>

The red shopping bag with two arrows opens the market homepage. The storefront
starts in your system's light or dark appearance. Use the sun or moon in the
header to switch for the current page session. Navigation, filters and photo
browsing respect the reduced motion preference.

## Account and inbox

Use the [personal center](docs/screenshots/account.jpg) to edit your default
suburb and contact channels, then open your listings, favorites, offers or trades.
The inbox keeps the selected category when you switch between all, unread and
read messages. Only the results change. A slower response shows a status message
after 250 ms. New searches and pagination take you to the first result.

![Dark inbox with example notifications](docs/screenshots/inbox-dark.jpg)

Screenshots use fictional accounts and local data. See the [changelog](CHANGELOG.md)
for the changes since v1.0.0.

## Try the desktop preview

From the repository root, run the following command with Python 3.

```sh
python3 -m http.server 8000 --bind 127.0.0.1 --directory web
```

Open [the local preview](http://127.0.0.1:8000/demo.html?preview).
Search for `bike` or `自行车`, select a suburb and radius, or set a maximum
price of zero to find free items. The suburb picker in search, listing creation
and account settings accepts place names, postcodes and common Chinese aliases.
Try `3128` for suburbs sharing a postcode or `墨大` for Parkville. Use the arrow
keys and Enter to choose, or Escape to keep your previous selection. Open the sofa to try the [photo gallery](docs/screenshots/item.jpg).
The [publish editor](docs/screenshots/publish.jpg) supports cover selection,
photo removal and a live preview using the same price labels as the catalog.
Static preview mode skips session restoration and disables uploads and writes.

All 40 examples are fictional and labeled 演示. They cover 20 Melbourne
suburbs and eight categories, with 20 negotiable, 15 fixed-price and five free
items. The [images and location data](docs/demo-photos.md) are served locally.
No example creates a database row, seller account, favorite or offer.

## Use the full marketplace

The [v1 Nginx entry point](deploy/v1.nginx.conf) serves `web/demo.html` at
`/`, proxies `/api/v1/` and forwards signed photo requests. Open the root
without the preview flag for real account actions. Real results appear first.
The optional examples share the filters and appear separately on the first
page. Uncheck 显示演示商品 for API results alone.

- Set a contact method in the personal center. Manage listings, favorites,
  outgoing offers and trades there.
- Publish with one to nine photos. Buyers can request a fixed-price purchase,
  make an offer or request free pickup. Sellers see offers by listing.
- Compare each negotiation round with the original price. After acceptance,
  the buyer confirms the reservation. Only then are selected contacts shared.
  Both parties confirm after the offline handover.
- The trade center counts down to server deadlines. Refresh after the other
  party acts. Messages support unread filtering, categories on the current
  page and links back to the relevant record.

See the [requirements](docs/PRD.md), [architecture](docs/ARCHITECTURE.md),
[API contracts](docs/contracts/README.md) and [release gates](docs/ROADMAP.md).

## Build and test

Use JDK 21, Docker and the Maven wrapper. The integration tests start disposable
PostgreSQL 17 and Redis 7.4 containers and generate their own test keys. Run
from the repository root.

```sh
java -version
./mvnw -B verify
node --test web/demo/*.test.mjs
```

Use Node.js 22 or newer for the browser logic tests. For an optional Chromium
check of both themes, contrast and motion, start the static preview above.
With `playwright-core` and `axe-core` installed, run
`CHROMIUM_PATH=/path/to/chromium node scripts/tests/storefront.mjs`.
You can also set `PW_MODULE` and `AXE_MODULE` to the installed module directories.

The root reactor builds seven modules. Only `marketplace-app` produces a Spring
Boot executable. Flyway migrations create 26 tables on a fresh database.
The tests cover concurrent startup, cross-module rollback, account sessions
and changes to contact channels. See the [roadmap](docs/ROADMAP.md) for the
remaining browser and release checks.

## Run the application locally

Use an isolated PostgreSQL 17 database and a dedicated Redis 7.4 instance for
authentication. Flyway runs at startup. Keep test credentials and key files
outside the checkout. Do not connect to an existing installation.

| Environment variable | Value |
| --- | --- |
| `SPRING_DATASOURCE_URL` | PostgreSQL JDBC URL for the disposable database |
| `SPRING_DATASOURCE_USERNAME` | Database role with permission to apply migrations |
| `SPRING_DATASOURCE_PASSWORD` | Password for that role |
| `MARKETPLACE_AUTH_PUBLIC_KEY` | File URI for the RSA public key in X.509 PEM format |
| `MARKETPLACE_AUTH_PRIVATE_KEY` | File URI for the matching PKCS#8 PEM private key |
| `MARKETPLACE_AUTH_ORIGIN` | Exact trusted HTTPS origin, including any non-default port, with no path or trailing slash |
| `MARKETPLACE_AUTH_REDIS_ADDRESS` | URI of the authentication Redis instance |
| `MARKETPLACE_AUTH_REDIS_PASSWORD` | Redis password if the instance requires one |

Use a key pair of at least 2048 bits. Replicas must share the same key pair,
trusted origin, database and authentication Redis. After the build, supply
the settings above and start the packaged application on loopback.

```sh
java -jar marketplace-app/target/marketplace-app-*.jar --server.address=127.0.0.1
```

A direct HTTP smoke test can verify that an anonymous request to
`GET /api/v1/users/me` returns 401 without a session cookie. Browser testing
of secure refresh cookies requires HTTPS at the configured origin.

### Photos and background services

For uploads, set `MARKETPLACE_STORAGE_ENDPOINT` to a private S3-compatible
service and `MARKETPLACE_STORAGE_PUBLIC_ENDPOINT` to the browser-facing
HTTPS origin. Set `MARKETPLACE_STORAGE_BUCKET` to `market-photos` for the
included proxy, provision that bucket and supply
`MARKETPLACE_STORAGE_ACCESS_KEY` and `MARKETPLACE_STORAGE_SECRET_KEY`.
See [the v1 service configuration](deploy/compose.v1.yaml) for the separate
listing cache, RocketMQ, outbox and scan switches. The stack expects an
external edge network, mounted keys and a packaged application.
The static preview needs none of these services.

### Optional email delivery

QQ Mail SMTP and [Resend](https://resend.com/docs/api-reference/emails/send-email)
use the existing authorized delivery queue and the recipient's account
address. Each adapter sends a notification summary with a link to the inbox. Private
contact values and negotiation messages are excluded. Supply configuration
outside the checkout through the runtime environment.

| Variable | Purpose |
| --- | --- |
| `MARKETPLACE_EMAIL_DRAIN_ENABLED` | Defaults to false. Explicitly enable only after checking pending deliveries. |
| `MARKETPLACE_EMAIL_PROVIDER` | Choose `qq` for QQ SMTP or `resend` (default) |
| `MARKETPLACE_EMAIL_QQ_ADDRESS` | Public QQ mailbox address, also used for SMTP login |
| `MARKETPLACE_EMAIL_QQ_CODE` | Dedicated QQ Mail SMTP authorization code, supplied only at runtime |
| `MARKETPLACE_EMAIL_TOKEN` | Resend API key with sending permission |
| `MARKETPLACE_EMAIL_FROM` | Sender address on a verified Resend domain |

Use a dedicated public mailbox. The QQ sender name is `墨尔本集市`. Recipients
can still see the configured mailbox address in the From header. Keep personal
addresses out of this configuration.

Missing or blank credentials leave the selected transport inactive. The two
providers use separate credentials. QQ uses implicit TLS on `smtp.qq.com:465`
with certificate and hostname verification. After SMTP acceptance the stored
reference identifies the submitted Message-ID. SMTP offers no idempotency key.
Resend uses the frozen queue key for idempotency. An ambiguous response remains UNKNOWN for
manual review because lookup by queue key is unavailable. Provider acceptance
does not establish inbox delivery.

### Acceptance still pending

External email delivery awaits credentials and a controlled end-to-end check.
Mobile-specific design and performance validation remain outside this desktop release. The static examples illustrate browsing only.

### Existing contact rows

Migration V5 adds `contact_value_not_blank` with `NOT VALID`. PostgreSQL
checks new and updated values immediately. Earlier rows are left intact.
An existing blank value does not count toward a trade's contact coverage.
The owner can replace or remove it without changing the original grant.

## Reproducing the earlier implementation

The earlier services live under `marketplace-legacy` while their regression
coverage moves into the new modules. They have a separate reactor. CI still
runs their checks, including the broker restart and search fixtures.

```sh
(umask 022 && ./mvnw -B -f marketplace-legacy/pom.xml verify)
```

Run one copy of that suite at a time. The broker test needs ports 19876, 11909
and 11911. Use an isolated Docker host. See the [baseline evidence](docs/testing/v1-baseline.md)
for the file mode dependency and the [contract checks](docs/contracts/README.md)
for the HTTP and event examples.

The former web client, legacy deployment scripts and [performance report](docs/REPORT.md)
refer to the historical services. Reproduce the original layout from Git commit
`9993a57`. Keep those environments and credentials separate from v1.0.
