# M6 front end — design

Status: phase 1 (prototype, approved) and phase 2 (all views, demo removed). Owner decisions (2026-12-03, `note/decisions.md`): plain HTML, CSS and ES
modules; no framework, no build step; nginx serves static files. Focus: colour, motion, layout.
Strict CSP applies (`default-src 'self'`): no inline scripts, no `style` attributes. The DOM helper
(`web/app/dom.js`) sets styles through the CSSOM (`style.setProperty`), which the policy allows.

## Tokens (`web/tokens.css`, checked by `scripts/design-contrast.py`)
Source: the owner's LeapAshore project, `web/app/globals.css` (colour, type, space, radius) and `web/app/motion.css`
(motion). Values are copied from there. Rules taken from it:
- **Neutral surfaces.** White and `#f6f6f6` in light; `#181818` and `#141414` in dark. Translucent tones
  (`--sunken`, `--hover`, `--selected`, `--line`, `--line-2`) layer on any surface.
- **Ink is the only action colour.** Primary buttons are near-black in light and near-white in dark. No brand hue.
- **Flat depth.** A tone step or a 1 px translucent rule. Only floating things (dialog, toast) carry `--shadow-float`.
- **Attention colours only for meaning.** Orange = reserved; red = error. Photo placeholders
  are neutral (`--sunken` with a category icon).
- **System font stack, no web font** (the page asks no other host for type): Latin system fonts first, then the CJK system fonts `PingFang SC`, `Hiragino Sans GB`, `Microsoft YaHei UI`, `Microsoft YaHei`, `Noto Sans CJK SC`, `Noto Sans SC`. Chinese text gets zero heading tracking and 1.6 body line-height. Sizes 12 to 24 px for the product
  (`--text-xs` to `--text-xl`), fluid headings; weights 400, 500, 600.
- **Space** on a 4 px base; radius 4 (tags), 6 (controls), 8 (containers); control height 36 px (44 px on phones).
- **Motion.** See the Motion section below (M6-04).
- **No contradictory states.** The listing badge and the mobile offer bar are derived from the listing *and* the viewer's trade (`effectiveStatus` in `views/listing.js`): a reserved or paid trade shows the listing as reserved even while the public projection still says available.
- **Contrast.** `python3 scripts/design-contrast.py` reads both palettes and checks 20 pairs (body text 7:1, other text
  4.5:1, input borders and focus ring 3:1) in light and dark; it exits 1 on a miss.

Deliberately not taken from LeapAshore: the sidebar app shell, the eight application "line" colours, the signage
numeral font, Chinese UI text and product copy. One addition: `--line-strong` for input borders, because
LeapAshore's translucent `--line-2` is about 1.3:1 and form controls need 3:1 (WCAG 1.4.11).

## Language (owner decision 2026-12-04: Chinese by default, English switch)
- `web/app/i18n/zh-CN.js` and `en.js` hold one flat string table each (same keys; `scripts/tests/i18n-keys.mjs` fails on a missing or unknown key); `t(key, {params})` in `i18n/index.js`. No framework, no build step.
- Default `zh-CN`. The header toggle 中文 / EN stores the choice in `localStorage` (`marketplace-lang`); `?lang=en` overrides one page view (used for screenshots). `<html lang>` follows the language (set early by `theme-init.js`, then by the module) and so do document titles. Changing language redraws the header and the current view without a reload.
- Everything the UI says is in the tables: the static `noscript` text in `index.html` (both languages), toasts, error text (`friendly()` maps known codes and never shows server wording), relative times and dates (`Intl` with `zh-CN` / `en-AU`), condition, category and status labels.
- Money is Australian dollars written `A$120` or `A$12.50` in both languages, so the currency is never ambiguous.
- User content (titles, descriptions, suburb names) is shown as written. Suburbs stay English because the API matches them by name.
- Chinese copy follows the same rules as English: plain words, no internal terms, the payment action is always 确认已付款 ("Mark as paid").

## Layout grid
Container 1200 px, fluid gutters. Home: one-line heading, category chips and one row of filters, so the first row of
cards is fully visible at 1440x900. Listing grid: 4 columns above 70 rem, 3 to 52 rem, 2 below. Detail: two
columns above 52 rem; left is the photo (3:2) and the description, right is badges, title, price, the offer panel
and the facts. Below 52 rem it is one column (photo, title and price, facts, description, offer panel) with a
sticky "Make an offer" bar that hides once the panel is on screen. Chips scroll horizontally on phones and the
filters sit behind a "Filters" button. Tap targets are 44 px on phones.

## Views and modules
Hash routes keep nginx free of rewrite rules: `#/` (home, filters in the query), `#/listing/<id>`, `#/sell` and
`#/sell/<id>` (create, edit), `#/mine` (my listings), `#/deals?role=BUYER|SELLER` (my offers and trades). Only
`#/`-prefixed hashes are routes; the skip link's `#main` is handled by a click handler.
```
web/index.html            shell (marketplace is the home page)
web/app/main.js           router → view, header, focus and title on route change
web/app/router.js         hash parsing, page-number validation
web/app/client.js         HTTP client (idempotency keys, correlation ids)
web/app/api.js            request() with silent refresh + friendly() error text
web/app/session.js        shared session store, cross-tab rotation, sign-in/up/out
web/app/poll.js           visibility-aware refresh timer
web/app/i18n/             zh-CN.js, en.js, index.js (t(), setLang())
web/app/views/            home, listing, sell, mine, deals
web/app/components/       header, auth-dialog, confirm, listing-card, listing-actions, state, toast
web/app/{art,categories,format,dom}.js   photo placeholder, fixed lists, formatting, DOM builder
web/app/app.css           product styles (imports tokens.css, base.css)
```

## Copy rules
Plain language for buyers and sellers. Never show UUIDs, status enums (`PAID_SIMULATED`), category keys,
idempotency or correlation references, "projection", "outbox" or "tradability". Categories are shown by label
("Sports & outdoors"), conditions as "Like new", offers and trades by what happens next ("Waiting for the seller
to reply"). API errors go through `friendly()`: known codes map to a sentence, everything else to a generic one;
technical details are not displayed. Money is whole dollars unless cents exist. The system takes no money: say that the buyer pays the seller
directly and then marks the trade as paid, and never promise a refund by the site.

## Session and token refresh (`session.js`, `api.js`)
- Access token life is about 15 minutes; the refresh token is single use and rotates (user contract).
- The session lives in `localStorage` (lead decision, review of phase 1): it is shared by every tab and survives closing the
  tab. A duplicated tab therefore cannot rotate a stale copy of the refresh token. Trade-off: tokens are readable by any
  script on the origin, which the strict CSP (no inline script, same-origin only) is there to prevent.
- Refresh is serialized across tabs with `navigator.locks`; inside the lock the stored session is re-read, and if another
  tab already rotated the token this tab adopts the result without a network call. A `storage` listener (and `pageshow`
  for the back-forward cache) carries sign-in, sign-out and rotation to every tab.
- A timer refreshes 60 s before expiry; `request()` also awaits a refresh when under 30 s remain; a tab that becomes
  visible again checks immediately.
- A refresh the server rejects, or whose outcome is unknown (network error, 5xx), ends the session: the same token is never
  retried. A 429 was not processed, so it is retried after `Retry-After` (up to three times) and does not end the session.
- A 401 on a request triggers one refresh and one retry of that request.
- Sign-out waits for a refresh in flight, makes sure the access token is fresh, then revokes with the newest tokens; a
  generation counter drops late refresh results after a sign-in or sign-out.
- Views react only to `signed-in`, `signed-out` and `expired`; a silent rotation (`refreshed`) redraws nothing.

## Trade-status refresh (`poll.js`, `views/listing.js`)
Public listing status is a projection that can lag the trade by a few seconds, and an offer can change at any
time. While the detail view is open it re-reads the listing, the visitor's own offer for it and that offer's trade
every 6 s, redraws only when something changed, and shows "Updated hh:mm:ss". It pauses in hidden tabs (and
refreshes at once on return), backs off after errors (x2 up to 60 s) and stops when the view closes. After the
visitor sends or withdraws an offer it refreshes immediately. Phase-1 trade states are display only
(reserved, paid, complete, cancelled).

## Payment step
The system takes no money. After the seller accepts, the buyer pays the seller directly (in person or by
transfer) and taps 确认已付款 / "Mark as paid"; the trade then waits for both parties to confirm the handover. The
API endpoint is still `payment-simulation` and the status `PAID_SIMULATED` (contract names do not change); the UI
shows them as "已付款，待交接" / "Paid, awaiting handover". Cancelling says the trade is cancelled and that any money
already paid is settled between buyer and seller. An unpaid reservation is cancelled automatically at its deadline.

## Dev data
`scripts/seed-dev-data.py` fills a local stack with twelve ordinary listings from a dev seller account. It refuses any
base URL other than localhost and never deletes. Each listing gets its photos from `scripts/sample-photos/`
(Unsplash, see `docs/design/m6-04/photo-sources.md`); a dev listing seeded before M6-04 without photos gets them
through the normal take-down, edit and publish steps. `design-screens.mjs` uses that seller. Nothing on the live
site is seeded by the repository; the live sample listings got the same photos once through the one-off
`scripts/m6-04-sample-photos.py` (dry run by default, writes a JSON backup before changing anything).

## Phase 2 (built)
- **Sell / edit** (`views/sell.js`): title, description, category, condition, price, suburb. "Save draft" and "Publish" on a
  new listing; "Save" and "Save and publish" when editing. Only drafts and taken-down listings are editable; an available
  one asks to be taken down first. Photos are a fixed placeholder reference until M6-02.
- **My listings** (`views/mine.js`): status, view, edit, publish, take down.
- **My deals** (`views/deals.js`): buyer and seller tabs; offers (withdraw; accept or decline) and trades (mark as paid,
  confirm handover, cancel with a confirmation dialog). Refreshes every 6 s like the detail page.
- **Detail page for sellers:** edit, publish, take down and a link to the offers received.
- `demo.html`, `demo.js`, `demo.css` and `web/fonts` are deleted; the HTTP client moved to `web/app/client.js`.
- **No project page.** The About page (`about.html`, `about.js`, `status.js`, `app/project.js`) and its header link are removed; `/about.html` answers 404. The footer is one plain line with no links.

## Accessibility notes
Landmarks (banner, labelled navigation, `main`, footer) and a skip link that focuses `main`. Route changes move focus to
`main` and set the document title (a listing's title for its page). Dialogs are native modal `<dialog>`s (focus trap,
Escape, focus returned or moved to a sensible place after sign-in); the account menu is a disclosure button with
`aria-expanded`, closed by Escape. Category chips and the language toggle use `aria-pressed` and are updated in place so
focus is not lost; the header keeps focus across redraws. Live regions: the result count, toasts and form errors are
announced; the "Updated hh:mm:ss" text is not (only a pause or a refresh failure is). The mobile offer bar is `inert` and
`visibility: hidden` when not shown. Focus rings are never clipped (`.chips` has block padding). Reduced motion collapses
all animation and the smooth scrolls. Checked by `browser-smoke.mjs` (skip link, menu keyboard, no overflow at 390 px) and
by hand with the keyboard; no screen reader was run on a device.

## Known limits
No text search (the search service is local only), so browsing uses category, suburb, condition and price.
Sessions live in `sessionStorage` (per tab, ended on close).

## Photos (M6-02, ADR-013)
- `web/app/photos.js` (no app imports, tested under Node by `scripts/tests/photos.test.mjs`) shrinks a picked file with
  `createImageBitmap(file, {imageOrientation: 'from-image'})` and a canvas: JPEG, long edge 1600 px and 300 KB, plus a
  400 px thumbnail of 40 KB; it always re-encodes, which applies the camera rotation and drops EXIF/GPS, and fills
  transparency with white. Upload is one `POST /api/v1/photos` per photo through `XMLHttpRequest` (only it reports upload
  progress), one at a time, with a fixed `Idempotency-Key` per photo so a retry is the same upload.
- The photo list is a small state object (`createPhotoSet`): up to 6 slots, reorder, remove, retry. The sell form keeps
  it across a language switch. Saving waits for uploads and refuses failed ones; with no photo the listing gets the
  `static/no-photo.jpg` reference and shows the category placeholder.
- Previews are the thumbnail canvases themselves, so the strict CSP gets **no** `blob:` or `data:` image source.
- Cards and rows load `<ref>-t.jpg`; the detail page loads the large image with a thumbnail strip (`components/gallery.js`).
  A ref that is not `p/<uuid>.jpg` or `static/<name>.jpg`, or a file that fails to load, shows the placeholder.
- Texts are `photo.*`, `sell.photos*` and `detail.photoOf` in both language tables; errors are plain sentences per cause
  (cannot open, too large, quota, storage full, too many uploads, signed out, network).

## Motion (M6-04)
Purpose: feedback and continuity, never decoration (eBay Playbook's "baseline volume"; research in
`docs/design/research/`). Rules, checked by `node scripts/tests/motion-css.mjs`:
- **Only `transform`-family properties (`translate`, `scale`) and `opacity` animate.** Tone changes on hover
  (background, border, text colour) and focus rings switch instantly. `display`/`overlay` may flip discretely at
  the end of an exit. Nothing that moves changes layout, so there is no shift around it.
- **Durations and easing are tokens** (`web/tokens.css`, from LeapAshore): `--motion-instant` 100 ms (press),
  `--motion-fast` 140 ms (exits, menu), `--motion-normal` 180 ms (arrivals, page), `--motion-smooth` 220 ms (dialog,
  photo zoom), `--motion-emphasis` 300 ms; `--motion-ease` for state changes, `--motion-out` for arrivals;
  `--motion-distance` 4 px, `--motion-scale` .985, `--motion-press` 1 px, `--motion-zoom` 1.03, `--motion-stagger`
  25 ms; the two loops are `--motion-loop` (skeleton sweep) and `--motion-breathe` (live dot).
- **Reduced motion** (`prefers-reduced-motion: reduce`): `base.css` collapses every animation and transition to
  ~0 ms, including the view-transition pseudo-elements, and `main.js` does not start a view transition at all.

| What | Motion |
|---|---|
| Buttons, chips, cards, gallery thumbs | press sinks 1 px (`translate`, 100 ms); hover tone is instant |
| Card hover (pointer devices) | photo zooms to 1.03 inside its clipped frame (220 ms) |
| Page change (`main.js`) | `document.startViewTransition`: old page fades out (140 ms), new one fades in with a 4 px rise (180 ms); the header has its own `view-transition-name` and stays still. Without the API `main` gets `.page-in` (same fade-in). Focus moves to `main` and the title changes inside the swap, after the new page is in. |
| Dialogs | scale .985 → 1, 4 px rise and fade (220 ms in, 140 ms out, `@starting-style` + `allow-discrete`) |
| Account menu | fade, 4 px drop and .985 scale from the top right, in and out; it is `inert` as soon as it closes, so keyboard and screen readers never reach a fading menu |
| Toast | rises in (220 ms); fades and sinks 4 px out (140 ms), removed on `transitionend` (timer as fallback) |
| Skeleton | a highlight sweeps across with `translate` (not `background-position`) |
| Gallery | the newly picked large photo fades in (180 ms) |
| List items | cards, rows and deals fade in with a 4 px rise, cards staggered by 25 ms (max 12) |

## Mark and hero (M6-04, owner choices 2026-12-06)
- The mark is a price tag (`web/icons/favicon.svg` is the source; the header draws the same path in
  `currentColor`). Favicon: SVG whose fill switches with `prefers-color-scheme` (an SVG used as an image keeps its
  own style despite the page CSP), plus `favicon-32.png`, `apple-touch-icon.png` (opaque white, iOS would fill
  transparency with black) and `icon-192/512.png` for `icons/manifest.json` (`.json` so nginx sends a JSON type).
  `node scripts/make-icons.mjs` renders the PNGs from the SVG.
- The hero is a heading and three plain deal rules that are all true of the system: 同城二手，当面交易 ｜ 本地自取 ·
  钱款直接付给卖家 · 本站不收任何费用. The rules stay visible on phones. Never add a promise the site cannot keep
  (guarantee, refund, reporting). Candidates and the rejected first round: `docs/design/m6-04/candidates.md`.
