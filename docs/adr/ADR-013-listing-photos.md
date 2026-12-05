# ADR-013 Listing photos

Status: Accepted by the lead (2026-12-05), PRD LST-01, D09. Implemented in M6-02 (backend and front end).

## Context

Sellers must attach photos to a listing and buyers must see them. Before this ADR the Listing
contract only carried opaque `imageRefs` (1–10 unique strings, ≤ 256 chars, pattern
`^[A-Za-z0-9][A-Za-z0-9/_-]*(\.[A-Za-z0-9_-]+)?$`, "not upload bytes, signed credentials, local
paths or external URLs"). `POST /listings` requires at least one, so a listing cannot exist
without a ref. The owner asked (2026-12-05) to "add the photo upload feature and compress the
images", and for the product to read as a normal marketplace (no "demo" naming).

Constraints that shape every choice below:

- The shared server (2 vCPU, 3.6 GiB) runs another production app beside us. Container caps are
  384 MiB with `-Xmx160m` (Listing already uses about 270 MiB); PostgreSQL is 128 MiB with 16 MiB
  `shared_buffers` (ADR-009). Listing therefore never decodes pixels and streams every upload.
- Root filesystem: about **16 GB free (73% used)** after a prune on 2026-12-05, shared with the
  other site. Docker images, build cache and volumes are not ours to prune. Photos need a small
  hard cap, and the cap stays small even though more space is free now (the host is shared and
  the prune is not a guarantee).
- No new paid services or accounts. Demo-scale marketplace, not a media platform.
- Contract rules (docs/contracts/README.md): within `/api/v1` changes are additive; keyed
  commands use `Idempotency-Key` (ADR-006); IDs are UUIDv7 (ADR-007).
- The dev stack (`scripts/dev-up.sh`) is derived from `deploy/compose.server-lite.yaml` by
  `scripts/dev-config.py`, so whatever runs on the server runs locally.

## Decision

1. **Bytes live in a Docker named volume** (`photo-data`) that Listing writes and the existing
   `web` nginx serves read-only at `/photos/`. No new container, JVM, account or byte table.
2. **The browser compresses**: canvas → JPEG, long edge ≤ 1600 px and ≤ 300 KB, plus a 400 px
   thumbnail ≤ 40 KB. The server never decodes pixels; it validates and sanitises.
3. **The server never trusts the client**: JPEG only, a streaming marker-level parse, dimension
   and size caps, and a lossless rewrite that drops every metadata segment (EXIF/GPS, XMP, ICC,
   comments) and every byte after EOI.
4. **One idempotent multipart `POST /api/v1/photos`** per photo (parts `image` and `thumb`)
   returning `{ref, bytes, width, height}`. The seller then sends refs in the existing
   `imageRefs`; the Listing API shape does not change.
5. **Refs**: uploaded photos are `p/<uuidv7>.jpg`; the thumbnail of any `X.jpg` is `X-t.jpg`.
   The shipped placeholder is `static/no-photo.jpg` (served from `web/img/static/`, added with the
   front end). URL = `/photos/` + ref.
6. **Immutable caching** (`max-age=31536000, immutable`); a ref is never reused.
7. **No delete endpoint.** An hourly garbage collector removes unreferenced photos after 24 h and
   photos of listings archived more than 30 days ago.
8. **Hard caps** (all overridable by env): 300 MiB total, 100 stored photos and 30 MiB per seller, 512 KiB
   (image) + 64 KiB (thumb) per photo, and a 1.5 GiB free-space floor.
9. **Up to 6 photos per listing** is a product limit enforced by the front end only (lead decision
   2026-12-05). The contract and the database CHECK keep 1–10 refs: narrowing them would break v1
   clients and existing rows.

## Options considered

### Q1. Where do the bytes live?

| Option | For | Against |
|---|---|---|
| **A. Named volume + nginx static (chosen)** | Zero new moving parts. nginx already runs, serves with `sendfile`, ETag and range support, and costs no JVM heap. Dev and server are identical. | Bytes are outside PostgreSQL, so a DB restore does not restore files (Q9). |
| B. PostgreSQL `bytea` / large objects | One store, transactional with the row. | PG has 128 MiB and 16 MiB `shared_buffers`; every image read would pass through PG, the 160 MiB-heap JVM and the gateway. WAL and dumps grow with every photo, and the `listings` publication/slot shares that WAL. |
| C. MinIO (S3-compatible) | Real object API, presigned URLs. | An extra container and credentials on a server with no memory budget left. Footprint not measured, so any figure would be a guess. |
| D. External S3/R2/B2 | Offloads disk. | New account and possibly cost: excluded. |

Layout: `/var/photos/p/<uuid>.jpg` and `/var/photos/p/<uuid>-t.jpg` (flat; the cap keeps it at a few
thousand files); temporary files in `/var/photos/tmp/`, never served. Compose: volume `photo-data`,
mounted `rw` at `/var/photos` in `listing` and `ro` in `web`.

A new named volume takes the owner of the directory baked into the **first image that mounts it**.
`Dockerfile.runtime` creates `/var/photos` owned by the `app` user (uid 10001), and `listing` is
created before `web` (`web` → `gateway` → `listing` in `depends_on`), so the volume is writable. If
`web` ever mounted first the volume would be root-owned and uploads would fail with a 5xx while
everything else works. Directories are created on first use, not at startup, so a mount problem
never prevents Listing from starting.

### Q2. Who resizes?

| Option | For | Against |
|---|---|---|
| **A. Client canvas, server validates (chosen)** | The phone does the work; an upload shrinks from 3–8 MB to about 340 KB at most, protecting disk and mobile data. Applies EXIF orientation. | Not a security boundary, so the server enforces limits (Q3). |
| B. Server decodes and resizes (ImageIO) | Trustworthy output. | A 12 MP decode is ~48 MB of `int[]` in a 160 MiB heap shared by the whole service; needs bomb checks and a concurrency gate; burns CPU on a shared 2-vCPU host. |
| C. nginx `image_filter` | No JVM. | Not in stock `nginx:alpine` (separate module), CPU on every miss, still needs a cache. |
| D. Store originals | Simplest. | 3–8 MB each: the cap holds ~40–100 photos. |

Client rules (plain ES module, no library; front-end task): decode with
`createImageBitmap(file, {imageOrientation: 'from-image', resizeWidth: …})`, draw to a canvas,
`toBlob('image/jpeg', q)`, retry `q` 0.82 → 0.5 until ≤ 300 KB (max 4 tries); thumbnail 400 px,
`q` 0.7, ≤ 40 KB. **Always re-encode**, even a small input: the canvas output removes metadata and
applies rotation. Inputs: anything the browser can decode (JPEG, PNG, WebP); output is JPEG only.

### Q3. Validation, sniffing and privacy (EXIF/GPS)

The server treats the upload as hostile. `JpegSanitizer` is a streaming marker walk (no library, a
few KB of buffers, memory independent of the image):

1. Part sizes: image ≤ 512 KiB, thumb ≤ 64 KiB (413 `PAYLOAD_TOO_LARGE`). The container also caps
   a file at 512 KB and the request at 600 KB (`spring.servlet.multipart.*`), and nginx caps the
   API body at 640 KB, so oversized bodies are cut off before they are spooled.
2. Declared part type must be `image/jpeg` (else 415). The **bytes are authoritative**: `FF D8`
   first, then segments.
3. Accepted: baseline, extended or progressive Huffman (SOF0/1/2), 8-bit, 1 or 3 components,
   exactly one frame header, a scan before EOI. Dimensions 1..2048 per side and ≤ 4 MP for the
   image; ≤ 512 px per side for the thumbnail. Anything else (CMYK, arithmetic, lossless,
   12-bit, DNL, truncated, no scan) → 422 `UNPROCESSABLE_CONTENT`.
4. **Rewrite instead of reject**: only DQT, DHT, DRI, SOF, SOS + entropy data (with RSTn) and EOI
   are written. Every APPn (EXIF with GPS, XMP, ICC, Adobe), COM and all bytes after EOI are
   dropped. This is lossless, strips GPS even from a non-browser client, and removes JPEG/ZIP or
   JPEG/HTML polyglot trailers. A kept segment must have exactly the structure of its type, so none can
   be used as a free-form container: DQT is n × (1 + 64 or 128) bytes with a valid precision and table
   id; DHT is 17 + Σcounts per table (≤ 256 symbols); DRI is 4 bytes long; SOS is 6 + 2·Ns with Ns ≤ the
   frame's components and every component id belonging to the frame once; the frame has unique
   component ids and sampling factors 1..4. The number of segments is capped (256 read, 128 kept) and
   the kept header bytes too (16 KiB; a real file needs about 1 KiB, a per-scan-table progressive one
   a few KiB). Tests cover each of these with real JPEGs (progressive, grayscale, restart/stuffed
   data, metadata after the scan and between scans, thumbnails, garbage between segments, a scan
   before the frame, a 0xFFFF length running out of bytes).
   **Limit of the claim:** the entropy-coded scan data is opaque without decoding, so it is copied as
   is and can still carry arbitrary bytes, but only as image data inside the 512 KiB cap, never as
   readable metadata or a trailer.
5. The sanitised bytes go to `tmp/` through a `DigestOutputStream`.

Caveats, accepted: dropping EXIF also drops orientation (the browser already applied it; a
non-browser client sending a raw sideways JPEG gets a sideways image). Dropping ICC and an Adobe
APP14 `transform=0` marker can change colours of wide-gamut or RGB-encoded JPEGs; the canvas
output of our own front end is sRGB YCbCr, so this does not affect the supported client.

Not done, on purpose: virus scanning and moderation (PRD: P2), perceptual de-duplication, and a
pixel decode to "prove" the image renders (a broken JPEG only breaks that one image; it is served
as `image/jpeg` with `nosniff` and a sandbox CSP).

### Q4. Upload API shape

| Option | Verdict |
|---|---|
| **A. `POST /api/v1/photos`, `multipart/form-data`, one photo per request (chosen)** | Atomic (image + thumb together), uses the gateway/auth path, one standard parser. The client loops over its files. |
| B. Raw `image/jpeg` body, one request per variant | Simpler parser, but a thumbnail upload becomes a second state to track. |
| C. Presigned/direct-to-storage upload | Needs an object store with signing (Q1 C/D). |
| D. Base64 in JSON | +33% bytes and heap. |

Contract (additive, `listing-api.yaml` 1.1.0, `errors.md`):

```
POST /api/v1/photos
Authorization: Bearer <JWT>            any authenticated user
Idempotency-Key: <uuid>                required
Content-Type: multipart/form-data      parts: image, thumb (both image/jpeg)
201 {"ref":"p/<uuidv7>.jpg","bytes":<stored image+thumb>,"width":W,"height":H}
```

Errors reuse existing codes (VALIDATION_FAILED 400 for a missing part or key, 413, 415, 422,
IDEMPOTENCY_KEY_REUSED 422) and add `PHOTO_QUOTA_EXCEEDED` (409, per-seller cap) and
`PHOTO_STORAGE_FULL` (507, global cap or free-space floor).

**Idempotency** keeps the ADR-006 scope `(user, key)` but does not use the `idempotency_keys`
claim helper (a deviation from the first draft, for a concrete reason): that table is tied to a
listing id and a route constant, and its 30-second lease protocol exists for commands that span
a Trade call. Here the registry row is the record: `listing_photos` has `UNIQUE (seller_id,
request_key)` and a request hash (SHA-256 of the sanitised image, its length, then the sanitised
thumb). Check, file move and insert run under one `pg_advisory_xact_lock`, so concurrent retries
with one key serialise and the later ones replay the stored response. A replay is answered
before the caps are checked, so it works even when storage is full. A different hash for the same
key is `IDEMPOTENCY_KEY_REUSED`. The row lives as long as the photo, so replay is stricter than
the 24 hours of listing commands, which is harmless.

**Routing and rate limit.** Gateway route `photos` (`Path=/api/v1/photos`) to Listing; the default
`anyExchange().authenticated()` covers auth. Uploads are their own admission tier `upload`
(ADR-012 amendment): Sentinel local cap 30/s (taken after the user bucket), plus a per-identity bucket `gov:v1:upload:<identity>`
of **0.5 tokens/s, capacity 12** on top of the existing IP and user buckets. A listing takes at
most 6 photos, so the burst allows about two listings, then 30 uploads a minute. Listing edits and
other writes do not draw from the upload bucket. nginx buffers the request body before proxying,
so a slow mobile upload ties up nginx, not a Tomcat thread.

**Upload admission order.** The global Sentinel cap for uploads is taken only after the per-user bucket
admitted the request, so one user hammering the endpoint cannot use it up for everybody (anonymous
requests never get that far: the gateway's security filter answers 401 before admission). The upload
tier is decided on the normalised path, without a trailing slash or `;path` parameters, because the
route matches those spellings too.

**A malformed multipart body** (declared boundary, garbage content) is `400 VALIDATION_FAILED`
problem+json from the shared exception handler, never a 500 with a stack trace.

**Processing** is single-pass and streaming: each part is read from the container's temp file
through the sanitiser into `tmp/<id>.jpg` / `tmp/<id>-t.jpg` (8 KiB buffers), so heap use does not
grow with concurrency and no semaphore is needed. Write order (crash-safe without a transaction
across file and DB): sanitise to `tmp/` → under the lock check replay, caps and free space →
atomic rename into `p/` → insert the row → respond. A failure after the rename leaves files without
a row; the sweeper (Q7) removes them. Temp files are deleted in a `finally`.

### Q5. How `imageRefs` map to files

- Refs are strings exactly as the contract says; **the Listing request/response shape does not
  change**, no validation is narrowed (v1 compatibility).
- `p/<uuidv7>.jpg` → `/photos/p/<uuidv7>.jpg` (image) and `/photos/p/<uuidv7>-t.jpg` (thumb).
- `static/<name>.jpg` → files shipped in `web/img/static/`, served as `/photos/static/…`.
  `static/no-photo.jpg` is the **placeholder**: a listing always has a valid ref even when uploads
  fail or storage is full. Any other unknown ref string renders as the placeholder.
- Front end: thumbnails in cards and search results, the large image on the detail page, the
  placeholder on `img` error (also covers a missing or restored-from-older-backup file).
- The server does not verify that a submitted `p/` ref exists or belongs to the caller: attaching
  someone else's ref only shows an image the caller could already download, and the check would
  narrow accepted values. Revisit if photos ever need access control.
- Search and CDC carry `imageRefs` unchanged (ADR-011); photos are immutable, so ADR-010's cache
  needs no invalidation.
- Registry table (Flyway V6, listing DB): `listing_photos(id, seller_id, request_key,
  request_hash, bytes, width, height, created_at)`, used for caps, idempotency and GC. It is a new
  table with no change to existing ones, so the previous release keeps working after a rollback
  (forward-only migration, no down script).

### Q6. Caching and serving headers (deploy/nginx.conf)

Stock modules only. `location ^~ /photos/p/` aliases the volume, `^~ /photos/static/` aliases
`web/img/static/`; `^~` beats the regex locations and the dotfile deny. Both: `GET`/`HEAD` only,
no autoindex (403 on the directory), and

```
add_header Cache-Control "public, max-age=31536000, immutable";   # no "always": 404s are not cached
add_header X-Content-Type-Options nosniff always;
add_header Referrer-Policy strict-origin-when-cross-origin always;
add_header Content-Security-Policy "default-src 'none'; sandbox" always;
```

A location's `add_header` replaces the inherited server-level ones, so the security headers are
repeated (checked by `scripts/tests/web-headers.mjs`: unique values, and no Cache-Control on a
404). Content type comes from `mime.types` (`image/jpeg`). The `/api/` location keeps `no-store`
and gets `client_max_body_size 640k` (nothing else in the API is larger). Immutable for a year is
safe because a ref is never reused or overwritten.

Photos are same-origin, so the page CSP `default-src 'self'` allows them. The uploader's previews are
the thumbnail **canvases** themselves, not `blob:` image URLs, so the page CSP needs no change and stays
strict (`web-headers.mjs` still requires the exact same policy on pages). Drafts are
protected only by ref unguessability (UUIDv7: 74 random bits) and no directory listing; photos are
public once the ref is known. Stated, not hidden.

### Q7. Deletion and orphans

No `DELETE` endpoint: removing a photo from a listing just stops referencing it. `PhotoGc`
(`@Scheduled`, 30 s after start and then hourly; one Listing instance runs, and a second run
deleting the same things is harmless):

1. A photo is **needed** if some listing references it and that listing is not archived or was
   updated less than 30 days ago (archive is final in v1, and the owner can still read an archived
   listing). One SQL statement finds up to 500 candidate photos older than **24 h** that nobody needs.
2. For each candidate, under the upload advisory lock: `DELETE … WHERE id=? AND still expired AND NOT
   EXISTS (referencing listing) RETURNING id`, then delete the files of a returned id. The re-check
   and the delete are one statement, so a listing committed after the candidates were chosen keeps its
   photo. This **narrows** the race, it does not close it: listing writes do not take the advisory lock,
   so a listing transaction that has inserted the ref but not yet committed is invisible to the delete.
   That window is microseconds to milliseconds on a photo that is already over 24 h old, and the UI
   shows the placeholder for a missing file. An error on one photo is logged and the run goes on; if the files
   of a deleted row cannot be removed, the next sweep (step 3) does it. Directories are never deleted.
3. Sweep `p/` for files with no row older than 24 h, and `tmp/` for anything older than 24 h
   (crash leftovers). Names that are not `<uuid>[-t].jpg` are left alone.
4. Log a warning with the count of rows whose files are missing (restore drift). Rows are kept.

A seller who composes a listing for more than 24 h after uploading, or removes a photo from a
listing and wants it back later, loses it; both are accepted at this scale.

Metrics: `marketplace.photos.bytes` (gauge of summed `bytes`, refreshed on upload and GC),
`marketplace.photos.uploads{outcome}` (`stored` or the ErrorCode name), `marketplace.photos.gc.deleted`.
No per-seller or per-listing labels (cardinality).

### Q8. Disk budget and hard cap

Planning figures (to be confirmed with real phone photos once the front end exists): a 1600 px
JPEG at q 0.8 ≈ 150–300 KB, a 400 px thumb ≈ 15–40 KB, so about 225 KB per photo on average,
576 KiB at the absolute per-photo limits.

| Limit | Value | Reason |
|---|---|---|
| Global stored bytes | **300 MiB** (`MARKETPLACE_PHOTOS_MAX_BYTES`) | 1.8% of the 16 GB free. About 1,300 photos at the planning average, ≥ 533 even if every upload is at its limits. |
| Free-space floor | **1.5 GiB** usable on the photos filesystem (`MARKETPLACE_PHOTOS_MIN_FREE_BYTES`) | Protects the other site and the host if the disk fills for other reasons. |
| Per seller | 100 stored photos (`MARKETPLACE_PHOTOS_MAX_PER_SELLER`) and 30 MiB (`MARKETPLACE_PHOTOS_MAX_BYTES_PER_SELLER`) | About 16 full listings of 6; 10 accounts at 30 MiB fill the 300 MiB cap, so the byte cap (not only the count) is what stops a few accounts from using all of it; abandoned uploads are reclaimed within 24 h. |
| Per listing | 6 in the UI, 10 in the contract | Decision 9. |
| Per file | image 512 KiB / 2048 px / 4 MP; thumb 64 KiB / 512 px | Q3. |

The cap check and the row insert run under the advisory lock, so the cap is exact. **When the cap
or floor is reached**: `507 PHOTO_STORAGE_FULL` (per seller `409 PHOTO_QUOTA_EXCEEDED`); nothing
stored is evicted; listing create/edit keeps working because `static/no-photo.jpg` is a valid ref.
The front end shows "photo storage is full" and offers "continue without photos". The owner's
levers: the env vars above, or freeing space.

### Q9. Backup implications

The server has no automated backup today (deploy README). PostgreSQL is the source of truth for
refs; photos are re-uploadable user content.

- Losing the volume, or restoring PG from a dump taken at another time, leaves refs pointing at
  missing files: images 404 and the UI shows the placeholder; listings, trades and search stay
  correct. GC logs the drift.
- A manual backup of the photos is one command and ≤ 300 MiB:
  `docker run --rm -v marketplace_photo-data:/v:ro -v "$PWD":/b alpine tar czf /b/photos.tgz -C /v .`
- App-only rollback (`deploy.sh`) keeps the volume. An older release without the `/photos/` nginx
  location shows placeholders until rolled forward; data is not lost.
- The volume is not in the CDC path and adds no WAL.

### Q10. Local dev and test

- `scripts/dev-config.py` derives the dev compose from `compose.server-lite.yaml`, so the volume,
  nginx locations and gateway route appear in `scripts/dev-up.sh` automatically. Dev volumes are
  disposable (`dev-compose.sh down -v`).
- Running Listing without Docker: `marketplace.photos.dir` defaults to `./data/photos`
  (gitignored); there is no nginx there, so images are only viewable through the compose stack.
- Tests (Listing, Testcontainers PostgreSQL + a temp photos directory): `JpegSanitizerTests`
  (metadata and trailer stripping, progressive/gray/stuffed data, truncation at every cut point,
  dimension limits, unsupported encodings), `PhotoUploadTests` (valid upload, GPS stripped,
  idempotent replay and concurrent retries, key reuse, rejects leave nothing behind, part limits,
  missing parts/key/token, free-space floor), `PhotoCapsTests` (per-seller and global cap exact,
  replay while full), `PhotoGcTests` (24 h grace, referenced, archived 30-day tail, crash
  leftovers, missing files), `PhotoHttpTests` (real Tomcat multipart and the 413 limit). Gateway:
  route requires auth, upload bucket. nginx: `/photos/` header check in `web-headers.mjs`.

## Failure modes

| Situation | Behaviour |
|---|---|
| Client resize skipped or file too big | 413/422 with a stable code; nothing stored. |
| Client disconnects mid-upload | nginx has not forwarded a complete body; nothing stored. |
| Crash after file rename, before DB row | Orphan files, swept after 24 h. |
| Retry of a timed-out upload with the same key | Replays the stored 201, even when storage is full. |
| Volume missing or mount wrong | Upload 5xx; existing images 404 → placeholder; the rest of Listing is unaffected. |
| Disk cap/floor reached | 507, listings still creatable with the placeholder. |
| GC deletes a ref still used | Not for live listings (needed set); archived > 30 days shows the placeholder. |

## Consequences

- Listing gains one endpoint, one table, one scheduled job and ~150 lines of JPEG parsing; no new
  service, image, port, memory budget or dependency. The gateway gains one route and one bucket.
- nginx gains static-file duties (32 MiB container; reads are page-cache backed and reclaimable)
  and compose gains one volume. `web`'s `/photos/` is the first non-code content it serves.
- Privacy: GPS and every metadata segment never reach disk, even from a non-browser client.
  Photos are public by ref (stated above).
- Not provided: image moderation, original-resolution storage, CDN, WebP/AVIF output, server-side
  resizing, per-image delete, access control for draft photos.

## Status of the implementation

Done (M6-02): contract 1.1.0 and `errors.md`, Flyway V6, `PhotoController` / `PhotoService` /
`PhotoRegistry`, `JpegSanitizer`, `PhotoGc`, metrics, gateway route and upload bucket, compose volume,
runtime image directory, nginx `/photos/` locations, `deploy/README.md` notes; front end
(`web/app/photos.js` compression + upload + photo list, `components/photo-picker.js`,
`components/gallery.js`, thumbnails on cards and rows, zh/en strings, `web/img/static/` placeholder);
checks: `scripts/tests/photos.test.mjs`, browser smoke with a real upload, `e2e.py` photo step,
`web-headers.mjs`, screenshots in `docs/design/m6-screens/`.
Still open: a measurement of real phone photo sizes to confirm the Q8 planning figures (the synthetic
test photos compress to the limits, but are not representative).

## Open questions for the owner/lead

1. Is a **300 MiB global cap, 100 photos per seller, 24 h / 30 d retention** acceptable on a disk
   with about 16 GB free that another production site shares?
2. Deploy-time checks (lead): a Caddy `request_body` limit on the market site below 1 MiB would break
   uploads, and the volume name `marketplace_photo-data` must not already exist (see `deploy/README.md`).
3. Should the owner's manual backup checklist include the photo volume?
