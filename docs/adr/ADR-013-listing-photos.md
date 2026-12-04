# ADR-013 Listing photos

Status: proposed (2026-12-04, M6-02 design; no code yet), PRD LST-01, D09

## Context

Sellers must attach 1–10 photos to a listing and buyers must see them. Today the
Listing contract only carries opaque `imageRefs` (1–10 unique strings, ≤ 256 chars,
pattern `^[A-Za-z0-9][A-Za-z0-9/_-]*(\.[A-Za-z0-9_-]+)?$`, "not upload bytes, signed
credentials, local paths or external URLs"). `POST /listings` requires at least one,
so a listing cannot exist without a ref. The demo front end types refs as text.

Constraints that shape every choice below:

- The shared server (2 vCPU, 3.6 GiB, ~1.3 GiB available) runs the other production
  app beside us. Container caps are 384 MiB with `-Xmx160m`; PostgreSQL is 128 MiB with
  16 MiB `shared_buffers`; the project is already at its memory budget (ADR-009).
- Root filesystem 59 GB, **6.9 GB free (88% used)**, shared with leapashore. Docker
  images, build cache and volumes are not ours to prune. Photos need a small hard cap.
- No new paid services or accounts. Keep it simple; the design is for a demo-scale
  marketplace, not a media platform.
- Contract rules (docs/contracts/README.md): within `/api/v1` changes are additive; every
  keyed command uses `Idempotency-Key` (ADR-006); IDs are UUIDv7 (ADR-007).
- The local dev stack (`scripts/dev-up.sh`) is derived from `deploy/compose.server-lite.yaml`
  by `scripts/dev-config.py`, so whatever runs on the server runs locally.

## Decision (summary)

1. **Bytes live in a Docker named volume** (`photo-data`) that the Listing service writes
   and the existing `web` nginx serves read-only at `/photos/`. No new container, JVM,
   account or database table of bytes.
2. **The browser resizes**: canvas → JPEG, long edge ≤ 1600 px and ≤ 300 KB, plus a 400 px
   thumbnail ≤ 40 KB. The server never decodes pixels; it *validates and sanitises*.
3. **The server enforces, never trusts the client**: JPEG only, marker-level parse,
   dimension/size caps, and a lossless rewrite that drops every metadata segment (EXIF/GPS,
   XMP, ICC, comments) and any trailing bytes.
4. **One idempotent multipart `POST /api/v1/photos`** per photo (image + thumb parts),
   returning a ref. The seller then sends the refs in the existing `imageRefs` field.
5. **Refs**: uploaded photos are `p/<uuidv7>.jpg`; shipped demo and placeholder images are
   `demo/<name>.jpg`. The thumbnail of any `X.jpg` is `X-t.jpg`. The Listing API shape does
   not change.
6. **Immutable caching** (`max-age=31536000, immutable`); refs are never reused.
7. **No delete endpoint.** An hourly garbage collector removes unreferenced photos after
   24 h and photos of long-archived listings after 30 days.
8. **Hard caps**: 300 MiB total, 100 photos per seller, 512 KiB + 64 KiB per photo, and a
   1.5 GiB free-space floor. When a cap is hit, uploads fail with a clear error and the
   seller can still list with the placeholder image.

## Options and recommendations

### Q1. Where do the bytes live?

| Option | For | Against |
|---|---|---|
| **A. Named volume + nginx static (recommended)** | Zero new moving parts. nginx already runs, serves with `sendfile`, ETag and range support, and costs no JVM heap. Dev and server are identical. | Bytes are outside PostgreSQL, so a DB restore does not restore files (see Q9). |
| B. PostgreSQL `bytea` / large objects | One store, transactional with the row. | PG has 128 MiB and 16 MiB `shared_buffers`; every image read would pass through PG, the 160 MiB-heap JVM and the gateway. The WAL and the DB dump grow with every photo, and the `listings` publication/slot shares that WAL. |
| C. MinIO (S3-compatible) container | Real object API, presigned URLs. | An extra container and credentials on a server with no memory budget left. I did not measure its footprint; any figure would be a guess. |
| D. External S3/R2/B2 | Offloads disk. | New account and possibly cost: excluded by the constraints. |

Recommendation: **A**. Layout `/var/photos/p/<uuid>.jpg` and `/var/photos/p/<uuid>-t.jpg`
(flat; the 300 MiB cap keeps it at a few thousand files). Temporary files live in
`/var/photos/tmp/` and are never served. Compose: volume `photo-data`, mounted `rw` at
`/var/photos` in `listing` and `ro` in `web`. The runtime image must create `/var/photos`
owned by uid 10001 (the `app` user) so a fresh named volume is writable; the volume is
initialised from that directory.

### Q2. Who resizes?

| Option | For | Against |
|---|---|---|
| **A. Client canvas (recommended), server validates** | Cheap: the phone does the work, and the upload shrinks from 3–8 MB to ≤ ~340 KB, which also protects the disk budget and mobile data. Applies EXIF orientation. | Not a security boundary, so the server must still enforce limits (Q3). |
| B. Server decodes and resizes (ImageIO) | Trustworthy output. | A 12 MP decode is ~48 MB of `int[]` before scaling, in a 160 MiB heap shared with the whole service. Needs header pre-checks against decompression bombs, a concurrency gate, and burns CPU on a shared 2-vCPU host. |
| C. nginx `image_filter` | No JVM. | Not in the stock `nginx:alpine` image (separate module), CPU on every miss, still needs a cache. |
| D. Store originals | Simplest. | 3–8 MB each: the cap holds ~40–100 photos. |

Recommendation: **A**. Client rules (plain JS, no library): decode with
`createImageBitmap(file, {imageOrientation: 'from-image', resizeWidth: …})`, draw to a
canvas, `toBlob('image/jpeg', q)`, retry `q` 0.82 → 0.5 until ≤ 300 KB (max 4 tries);
thumbnail 400 px, `q` 0.7, ≤ 40 KB. **Always re-encode**, even a small input, because the
canvas output is what removes metadata and applies rotation. Accept `image/jpeg`,
`image/png`, `image/webp` inputs (anything the browser can decode); output is JPEG only.
JPEG output works on every browser; WebP canvas encoding does not.

### Q3. Validation, sniffing and privacy (EXIF/GPS)

The server treats the upload as hostile. Because it never decodes, validation is a
**JPEG marker walk** (~100 lines, no library, no heap pressure):

1. Part sizes: image ≤ 512 KiB, thumb ≤ 64 KiB, whole request ≤ 600 KiB
   (`spring.servlet.multipart.max-file-size/max-request-size`; also nginx
   `client_max_body_size 640k`). Exceeding → 413 `PAYLOAD_TOO_LARGE`.
2. Declared part type must be `image/jpeg` (else 415), but the **sniff is authoritative**:
   bytes start `FF D8 FF`.
3. Walk segments until EOI. Accept only baseline/extended/progressive Huffman (SOF0/1/2),
   8-bit, 1 or 3 components. Image dimensions 1..2048 each side and ≤ 4 MP; thumb ≤ 512 px.
   Anything else (CMYK, arithmetic, lossless, truncated, no SOS) → 422
   `UNPROCESSABLE_CONTENT`.
4. **Rewrite instead of reject**: write only SOI, DQT, DHT, DRI, SOF, SOS + entropy data (with
   RSTn) and EOI. Every APPn (EXIF with GPS, XMP, ICC, Adobe), COM and all bytes after EOI are
   dropped. This is lossless, strips GPS even from a non-browser client, and removes
   JPEG/ZIP or JPEG/HTML polyglot trailers.
5. Store the rewritten bytes and record their size.

Caveat: dropping EXIF also drops orientation. The browser path has already applied it; a
non-browser client sending a raw sideways phone JPEG gets a sideways image. Acceptable:
the only supported client is our front end.

Not done, on purpose: virus scanning and content moderation (PRD lists image moderation as
P2), perceptual de-duplication, and a pixel decode to "prove" the image renders (a broken
JPEG only breaks that one image; it is served as `image/jpeg` with `nosniff`).

### Q4. Upload API shape

| Option | Verdict |
|---|---|
| **A. `POST /api/v1/photos`, `multipart/form-data`, one photo per request (recommended)** | Atomic (image + thumb together), uses the existing gateway/auth/idempotency path, one standard parser. The client loops over its 1–10 files. |
| B. Raw `image/jpeg` body, one request per variant | Simpler parser, but a thumbnail upload becomes a second state to track. |
| C. Presigned/direct-to-storage upload | Needs an object store with signing (Q1 C/D). Not applicable. |
| D. Base64 in JSON | +33% bytes and heap. |

Contract (additive; new `listing-api.yaml` path, minor `info.version` bump):

```
POST /api/v1/photos
Authorization: Bearer <JWT>            any authenticated user (a seller)
Idempotency-Key: <uuid>                required, ADR-006
Content-Type: multipart/form-data      parts: image (required), thumb (required)
201 {"ref":"p/<uuidv7>.jpg","bytes":<stored image+thumb>,"width":W,"height":H}
```

Errors reuse existing codes (VALIDATION_FAILED 400 for missing parts, 413, 415, 422,
IDEMPOTENCY_KEY_REUSED 422, REQUEST_IN_PROGRESS 409) and add two (also documented in
`errors.md`): `PHOTO_QUOTA_EXCEEDED` (409, per-seller cap) and `PHOTO_STORAGE_FULL`
(507, global cap or free-space floor).

Idempotency follows ADR-006 exactly: scope `(user, "POST /api/v1/photos", key)`, request hash =
SHA-256 over both part bodies, completed → replay the stored 201 without touching the
disk again. The Listing service reuses its existing claim helper; no new mechanism.

Routing: the gateway needs one route `photos` (`Path=/api/v1/photos`) to the Listing
service; the default `anyExchange().authenticated()` already covers auth and the "writes"
admission tier covers rate. nginx buffers the request body before proxying, so a slow
mobile upload ties up nginx, not a Tomcat thread.

Processing is single-pass with ≤ ~600 KiB in memory per request (parts go to temp files via
the container's multipart handling and are read back once), so no extra concurrency gate is
needed: Tomcat's 50 threads × 600 KiB worst case is ~29 MB, and the gateway's per-user
"writes" limit applies. If measurement says otherwise during implementation, add a fail-fast
semaphore (8) rather than a queue.

Write order (crash-safe without a transaction across file and DB): write
`tmp/<id>.jpg` and `tmp/<id>-t.jpg` → atomic rename into `p/` → insert the `listing_photos`
row (below) → respond. A failure after the rename leaves files without a row; the sweeper
(Q7) removes them.

### Q5. How `imageRefs` map to files

- Refs are strings, exactly as the contract says; **the Listing request/response shape does
  not change** and no validation is narrowed (v1 compatibility).
- `p/<uuidv7>.jpg` → `/photos/p/<uuidv7>.jpg` (image) and `/photos/p/<uuidv7>-t.jpg`
  (thumbnail). Both match the existing ref pattern (`-` and `/` are allowed).
- `demo/<name>.jpg` → static assets shipped in `web/img/demo/` (served as `/photos/demo/...`),
  with `-t.jpg` thumbnails. `demo/no-photo.jpg` is the **placeholder**: a listing always has a
  valid ref even when uploads fail or storage is full.
- Public URL = `/photos/` + ref; thumbnail = ref with `.jpg` → `-t.jpg`. Any other ref string
  (legacy or typo) renders as the placeholder. The front end uses the thumbnail in cards and
  search results and the large image on the detail page, and falls back to the placeholder
  on `img` error (also covers a missing or restored-from-older-backup file).
- The server does not verify that a submitted `p/` ref exists or belongs to the caller:
  attaching someone else's ref only shows an image the caller could already download, and
  adding the check would narrow accepted values. Existence is not a correctness property of a
  listing. This is deliberately left out; revisit if photos ever need access control.
- Search and CDC carry `imageRefs` unchanged (ADR-011); photos are immutable, so ADR-010's
  cache needs no invalidation.
- Registry table (Flyway V6, listing DB): `listing_photos(id uuid pk, seller_id uuid,
  bytes int, created_at timestamptz)`; used only for caps and GC. The PRD's logical
  `listing_images` table is not needed because refs stay in `listings.image_refs`.

### Q6. Caching and serving headers

Served by the `web` nginx (stock modules only). `^~` prefixes beat the existing regex
locations and the `/\.` deny:

```
location ^~ /photos/p/    { alias /var/photos/p/;                 # Listing's volume, read-only
                            limit_except GET HEAD { deny all; } }
location ^~ /photos/demo/ { alias /usr/share/nginx/html/img/demo/; }
# in both (no "always": 404s must not be cached):
add_header Cache-Control "public, max-age=31536000, immutable";
add_header X-Content-Type-Options nosniff always;
add_header Content-Security-Policy "default-src 'none'; sandbox" always;
types { image/jpeg jpg; }  default_type image/jpeg;
```

- Immutable for a year is safe because a ref is never reused or overwritten (UUIDv7).
  ETag/Last-Modified/Range come from nginx. The `/api/` location stays `no-store`, so
  listing JSON is always fresh while images are cached by browsers and Caddy.
- Photos are same-origin, so the existing `default-src 'self'` allows them. **Preview
  thumbnails in the uploader use `blob:` URLs, which that CSP blocks**: the HTML pages
  need `img-src 'self' blob:` (nginx change in the front-end task).
- Drafts are protected only by ref unguessability (UUIDv7: 74 random bits), no directory
  listing (`autoindex` off). Photos are public once the ref is known; stated, not hidden.

### Q7. Deletion and orphans

No `DELETE` endpoint: removing a photo from a listing just stops referencing it.
A garbage collector in the Listing service (`@Scheduled`, at startup and hourly; one
instance on this deployment, and deleting twice is harmless):

1. `referenced` = every ref in `listings.image_refs` where the listing is not archived **or**
   was last updated < 30 days ago. Archive is final in v1 ("no restore or hard delete"),
   and the owner can still read an archived listing, so photos get a 30-day tail.
2. Delete rows and files in `listing_photos` that are older than **24 h** and not in
   `referenced` (24 h covers a seller composing a listing; drafts can only be edited in
   DRAFT/OFFLINE, so a live listing never loses a photo it still uses).
3. Delete files in `p/` and `tmp/` with no row older than 24 h (crash leftovers).
4. Log a count of rows whose files are missing (restore drift). Do not delete the row.

Metrics: `marketplace.photos.bytes` (gauge of summed `bytes`), `marketplace.photos.uploads`
(outcome tag) and `marketplace.photos.gc.deleted`. Per-seller or per-listing labels are not
used (cardinality).

### Q8. Disk budget and hard cap

Planning figures (to be replaced by a measurement of real phone photos during
implementation): a 1600 px JPEG at q 0.8 ≈ 150–300 KB, a 400 px thumb ≈ 15–40 KB, so
**~225 KB per photo on average**, 576 KiB at the absolute per-photo limits.

| Limit | Value | Reason |
|---|---|---|
| Global stored bytes | **300 MiB** | 4.3% of the 6.9 GB free. ≈ 1,300 photos at the planning average, ≥ 533 even if every upload is at its limits. |
| Free-space floor | **1.5 GiB** usable on the photos filesystem (`FileStore.getUsableSpace`) | Protects leapashore and the host if the disk fills for other reasons. |
| Per seller | 100 photos stored (≈ 10 full listings) | One account cannot take the whole cap; abandoned uploads are reclaimed within 24 h. |
| Per listing | 10 | Existing contract. |
| Per file | image 512 KiB / 2048 px / 4 MP; thumb 64 KiB / 512 px | Q3. |

The cap check and the row insert run under `pg_advisory_xact_lock(<photo-quota key>)` so the
cap is exact; uploads are rare, so the lock costs nothing.

**When the cap or floor is reached**: uploads return `507 PHOTO_STORAGE_FULL` (per-seller:
`409 PHOTO_QUOTA_EXCEEDED`); nothing already stored is evicted; listing create/edit keeps
working because `demo/no-photo.jpg` is a valid ref. The front end shows "photo storage is
full" and offers "continue without photos". The owner can raise the cap by an env var
(`MARKETPLACE_PHOTOS_MAX_BYTES`) or free space; this is the only operational lever.

### Q9. Backup implications

The server has no automated backup today (deploy README: no manual backup for normal
deploys; "back up data separately before incompatible migrations"). PostgreSQL is the
source of truth for refs; photos are re-uploadable user content.

- Losing the volume (or restoring PG from a dump taken at another time) leaves refs that
  point at missing files: images 404 and the UI shows the placeholder; listings, trades and
  search stay correct. GC logs the drift.
- If the owner wants photos in a manual backup, it is one command and ≤ 300 MiB:
  `docker run --rm -v marketplace_photo-data:/v:ro -v "$PWD":/b alpine tar czf /b/photos.tgz -C /v .`
- App-only rollback (deploy.sh) keeps the volume. An older release without the `/photos/`
  nginx location shows placeholders until rolled forward; data is not lost.
- The volume is not in the Debezium/CDC path and adds no WAL.

### Q10. Local dev and test

- `scripts/dev-config.py` derives the dev compose from `compose.server-lite.yaml`, so the
  `photo-data` volume, nginx locations and the gateway route appear automatically in
  `scripts/dev-up.sh`; no extra step. Dev volumes are disposable (`dev-compose.sh down -v`).
- Running Listing without Docker: `marketplace.photos.dir` defaults to `./data/photos`
  (gitignored); there is no nginx there, so images are only viewable through the compose stack.
- Tests: the Listing integration tests use a temp directory and cover: valid upload and
  idempotent replay, EXIF+GPS stripped (fixture with GPS APP1; assert absent in the stored
  bytes), trailing bytes dropped, wrong type/oversize/oversized dimensions/truncated JPEG,
  both caps, GC (grace, archived tail, crash leftovers). A web/nginx test requests
  `/photos/...` headers once.
- Demo images: `web/img/demo/` ships `no-photo.jpg` and a few demo photos (+ `-t.jpg`),
  ≤ 500 KB in total.

## Failure modes

| Situation | Behaviour |
|---|---|
| Client resize skipped or file too big | 413/422 with a stable code; nothing stored. |
| Client disconnects mid-upload | nginx has not forwarded a complete body; nothing stored. |
| Crash after file rename, before DB row | Orphan files, swept after 24 h. |
| Retry of a timed-out upload with the same key | Replays the stored 201 (or 409 `REQUEST_IN_PROGRESS` while running). |
| Volume missing or mount wrong | Upload 5xx; existing images 404 → placeholder. |
| Disk cap/floor reached | 507, listings still creatable with the placeholder. |
| GC deletes a ref still used | Cannot happen for live listings (referenced set); archived > 30 days shows the placeholder. |

## Consequences

- The Listing service gains one endpoint, one table, one scheduled job and ~150 lines of JPEG
  parsing; no new service, image, port, memory budget or dependency.
- nginx gains static-file duties (32 MiB container; reads are page-cache backed and
  reclaimable) and the compose file gains one volume. `web`'s `/photos/` is the first
  non-code content it serves.
- Privacy: GPS and every metadata segment never reach disk, even from a non-browser client.
  Photos are still public by ref (stated above).
- Not provided: image moderation, original-resolution storage, CDN, WebP/AVIF output,
  server-side resizing, per-image delete, access control for draft photos.

## Implementation plan (separate task after review)

1. Contract: `/api/v1/photos` and the ref conventions in `listing-api.yaml` (+ `errors.md`).
2. Listing: Flyway V6, `PhotoController`/service, JPEG sanitizer with unit tests, GC job,
   metrics, properties (`marketplace.photos.dir/max-bytes/min-free-bytes`).
3. Gateway route; nginx `/photos/` locations, `client_max_body_size`, CSP `blob:`; compose
   volume + runtime image directory; `web/img/demo/`.
4. Front end (dev3): resize/upload component, previews, thumbnails in cards, placeholder
   fallback, storage-full message.
5. Measure real photo sizes to confirm the planning figures; record in the ADR.

## Open questions for the owner/lead

1. Is a **300 MiB global cap, 100 photos per seller, 24 h / 30 d retention** acceptable on a
   disk with 6.9 GB free?
2. Does the Caddy site block for `market.mortyyjt.site` set a `request_body` limit that would
   affect ~600 KiB uploads (Caddy has none by default)?
3. Is the `leapashore` stack using the same Docker volume namespace or fixed paths that
   could collide with `marketplace_photo-data`? (Our compose project name is `marketplace`.)
4. Should the owner's manual backup checklist include the photo volume?
