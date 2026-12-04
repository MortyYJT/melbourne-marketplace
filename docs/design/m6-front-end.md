# M6 front end — design

Status: phase 1 (prototype). Owner decisions (2026-12-03, `note/decisions.md`): plain HTML, CSS and ES
modules; no framework, no build step; nginx serves static files. Focus: colour, motion, layout.
Strict CSP applies (`default-src 'self'`): no inline scripts, no `style` attributes. The DOM helper
(`web/app/dom.js`) sets styles through the CSSOM (`style.setProperty`), which the policy allows.

## Tokens (`web/tokens.css`, checked by `scripts/design-contrast.py`)
- **Colour.** OKLCH palette in light and dark; dark follows the system or `html[data-theme]`
  (`app/theme-init.js`, header toggle, stored in `localStorage`). Warm paper and ink, one green accent,
  a yellow highlight reserved for the "Sample" label, cool blue for "waiting", green/amber/red for
  available/reserved/error. Pairs and minimum ratios: body text 7:1, other text 4.5:1, input borders and
  focus ring 3:1. `python3 scripts/design-contrast.py` prints every pair for both themes and exits 1 on a miss.
- **Type.** Host Grotesk 400/500 only (self-hosted, `web/fonts`); hierarchy comes from size, tracking and colour.
  Scale `--text-xs` 13 px to `--text-3xl`, fluid `--text-display-s` and `--text-section` for headings.
- **Spacing.** 2, 4, 8, 12, 16, 24, 40, 64 px (`--space-3xs` to `--space-2xl`); gutters 32/24/16 px at 60 rem and 40 rem.
- **Radius and shadow.** Cards 14 px, controls 10 px, pills fully round; two shadows (`--shadow-card`, `--shadow-lift`).
- **Motion.** `--ease-out` for entrances, durations 120 ms (press), 220 ms (hover, dialog), 420 ms (card rise).
  Used for: card entrance (staggered by 40 ms, first 12 only), hover lift, dialog pop, toast, skeleton shimmer,
  the "live" dot. `prefers-reduced-motion: reduce` collapses every animation and transition to ~0 ms in `base.css`.

## Layout grid
Container 1280 px, fluid gutters. Listing grid: 4 columns above 70 rem, 3 to 52 rem, 2 below (phones keep two
columns with smaller cards). Detail: 3:2 two-column (item, offer panel; the panel is sticky) above 52 rem,
single column below. Category chips scroll horizontally on phones; filters collapse behind a "Filters" button.
All tap targets are at least 44 px.

## Views and modules
Hash routes keep nginx free of rewrite rules: `#/` (home, filters in the query) and `#/listing/<id>`.
```
web/index.html            home shell (marketplace is the home page)
web/about.html            project page: status of M0–M5, architecture, live health (status.js)
web/app/main.js           router → view, mounts the header
web/app/router.js         hash parsing and links
web/app/api.js            request() with silent refresh + friendly() error text; wraps demo-api.js
web/app/session.js        session store, rotation, sign-in/up/out
web/app/poll.js           visibility-aware refresh timer
web/app/views/home.js     browse
web/app/views/listing.js  detail + offer + trade status
web/app/components/       header, auth-dialog, listing-card, state (loading/empty/error), toast
web/app/{art,categories,format,samples,dom}.js   photo placeholder, fixed lists, formatting, sample label, DOM builder
web/app/app.css           product styles (imports tokens.css, base.css)
```
`web/demo.html` and `demo.js` stay until phase 2 replaces them; both pages share the sessionStorage key.

## Copy rules
Plain language for buyers and sellers. Never show UUIDs, status enums (`PAID_SIMULATED`), category keys,
idempotency or correlation references, "projection", "outbox" or "tradability". Categories are shown by label
("Sports & outdoors"), conditions as "Like new", offers and trades by what happens next ("Waiting for the seller
to reply"). API errors go through `friendly()`: known codes map to a sentence, everything else to a generic one;
technical details are not displayed. Money is whole dollars unless cents exist. Say "simulated" wherever payment
appears. The sample label is always visible on sample listings.

## Token refresh (`session.js`, `api.js`)
- Access token life is about 15 minutes; the refresh token is single use and rotates (user contract).
- A timer refreshes 60 s before expiry; `request()` also awaits a refresh when under 30 s remain, and a tab that
  becomes visible again checks immediately.
- Refreshes are serialized (one in flight, shared by callers). A rejected, reused or unknown-outcome refresh is never
  retried with the same token: the session ends, the header says so, and the visitor signs in again.
- A 401 on a request triggers one refresh and one retry of that request.

## Trade-status refresh (`poll.js`, `views/listing.js`)
Public listing status is a projection that can lag the trade by a few seconds, and an offer can change at any
time. While the detail view is open it re-reads the listing, the visitor's own offer for it and that offer's trade
every 6 s, redraws only when something changed, and shows "Updated hh:mm:ss". It pauses in hidden tabs (and
refreshes at once on return), backs off after errors (x2 up to 60 s) and stops when the view closes. After the
visitor sends or withdraws an offer it refreshes immediately. Phase-1 trade states are display only
(reserved, paid (simulated), complete, cancelled).

## Sample listings
`scripts/seed-samples.py` creates twelve listings through the public API from a dedicated "Sample Seller"
account. Descriptions start with `[Sample] `; the UI shows a Sample badge and an explanatory note and strips the
marker. It only creates (skips titles that already exist) and never deletes. Run it against the server only on
the owner's go-ahead.

## Phase 2 (not started)
Create/edit listing and publish/unpublish; my listings; my offers and trades with accept/reject/withdraw, payment
simulation, handover confirmation and cancel; real photos after M6-02; retire `demo.html`/`demo.js`; remove test
leftovers on the server; keyboard and screen-reader pass; update the browser smoke test.

## Known limits
No text search (the search service is local only), so browsing uses category, suburb, condition and price.
Photos are generated placeholders until M6-02. Sessions live in `sessionStorage` (per tab, ended on close).
