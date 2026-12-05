// Unit tests for web/app/photos.js (run: node scripts/tests/photos.test.mjs). No browser needed: canvas and upload are fakes.
import assert from 'node:assert/strict';
import {fitWithin, compress, createPhotoSet, uploadFailure, photoPath, thumbPath, PhotoError, MAX_PHOTOS, LIMITS, PLACEHOLDER_REF} from '../../web/app/photos.js';

// Sizes
assert.deepEqual(fitWithin(4000, 3000, 1600), {width: 1600, height: 1200});
assert.deepEqual(fitWithin(3000, 4000, 1600), {width: 1200, height: 1600});
assert.deepEqual(fitWithin(800, 600, 1600), {width: 800, height: 600}, 'never enlarges');
assert.deepEqual(fitWithin(5000, 10, 1600), {width: 1600, height: 3}, 'rounds, at least 1 px');
assert.deepEqual(fitWithin(10, 5000, 1600).width, 3);

// Paths
const ref = 'p/01950000-0000-7000-8000-000000000001.jpg';
assert.equal(photoPath(ref), '/photos/' + ref);
assert.equal(thumbPath(ref), '/photos/p/01950000-0000-7000-8000-000000000001-t.jpg');
assert.equal(photoPath(PLACEHOLDER_REF), null, 'the placeholder is drawn by the page, not loaded');
for (const bad of ['pending/no-photo.jpg', 'https://evil.example/x.jpg', '//evil.example/x.jpg', '../p/x.jpg', 'p/x.png', '']) assert.equal(photoPath(bad), null, bad);

// Compression with a fake canvas: the encoder gets bigger files at high quality and smaller at low quality.
function fakeCanvas(sizeAt) {
  const made = [];
  const factory = (width, height) => {
    const canvas = {width, height, getContext: () => ({fillRect() {}, drawImage() {}, set fillStyle(_) {}, set imageSmoothingQuality(_) {}}),
      toBlob: (cb, type, quality) => { assert.equal(type, 'image/jpeg'); cb({size: sizeAt(width, height, quality), type}); }};
    made.push(canvas);
    return canvas;
  };
  return {factory, made};
}
{
  const {factory, made} = fakeCanvas((w, h, q) => Math.round(w * h * q * 0.35));   // 4000x3000 at q .82: far over 300 KB until shrunk
  const decodeCalls = [];
  const bitmap = {width: 4000, height: 3000, closed: false, close() { this.closed = true; }};
  const out = await compress({name: 'a.png'}, {decode: async (file, options) => { decodeCalls.push(options); return bitmap; }, canvasFactory: factory});
  assert.deepEqual(decodeCalls, [{imageOrientation: 'from-image'}], 'camera rotation is applied by the decoder');
  assert.ok(out.image.size <= LIMITS.imageBytes && out.thumb.size <= LIMITS.thumbBytes, `${out.image.size} / ${out.thumb.size}`);
  assert.ok(Math.max(out.width, out.height) <= LIMITS.longEdge);
  assert.ok(made.some(c => Math.max(c.width, c.height) === LIMITS.thumbEdge || Math.max(c.width, c.height) < LIMITS.thumbEdge));
  assert.equal(out.preview.width <= LIMITS.thumbEdge, true);
  assert.equal(bitmap.closed, true, 'the decoded bitmap is released');
}
await assert.rejects(compress({}, {decode: async () => { throw new Error('HEIC'); }, canvasFactory: () => {}}), error => error.reason === 'decode');
await assert.rejects(compress({}, {decode: async () => ({width: 4000, height: 3000}), canvasFactory: fakeCanvas(() => 10_000_000).factory}), error => error.reason === 'tooBig');

// Failure mapping
const reasonOf = (status, code) => uploadFailure(status, code).reason;
assert.equal(reasonOf(413), 'tooBig'); assert.equal(reasonOf(415), 'rejected'); assert.equal(reasonOf(422, 'UNPROCESSABLE_CONTENT'), 'rejected');
assert.equal(reasonOf(409, 'PHOTO_QUOTA_EXCEEDED'), 'quota'); assert.equal(reasonOf(507, 'PHOTO_STORAGE_FULL'), 'full');
assert.equal(reasonOf(429), 'rate'); assert.equal(reasonOf(401), 'auth'); assert.equal(reasonOf(500), 'generic');

// The photo set
const tick = () => new Promise(resolve => setImmediate(resolve));   // yields to the event loop; no timer
async function settle(set) { while (set.busy()) await tick(); }
function harness({failOnce = new Set()} = {}) {
  const uploads = [];
  const compressFake = async file => ({image: {name: file.name}, thumb: {name: file.name}, width: 10, height: 10, preview: {}});
  const upload = async (blobs, {key, onProgress}) => {
    uploads.push({name: blobs.image.name, key});
    onProgress(0.5);
    if (failOnce.delete(blobs.image.name)) throw new PhotoError('full');
    return {ref: `p/${blobs.image.name}.jpg`};
  };
  return {uploads, set: createPhotoSet({compress: compressFake, upload, initial: ['p/old.jpg']})};
}
{
  const {set, uploads} = harness();
  let notifications = 0;
  set.subscribe(() => notifications++);
  assert.equal(set.add([{name: 'a'}, {name: 'b'}]), 0);
  assert.equal(set.busy(), true);
  await settle(set);
  assert.deepEqual(set.refs(), ['p/old.jpg', 'p/a.jpg', 'p/b.jpg']);
  assert.deepEqual(uploads.map(u => u.name), ['a', 'b'], 'one at a time, in order');
  assert.ok(notifications > 4);
  // reorder
  const [old, a, b] = set.items;
  set.move(b.id, -2);
  assert.deepEqual(set.refs(), ['p/b.jpg', 'p/old.jpg', 'p/a.jpg']);
  set.move(b.id, -1); assert.deepEqual(set.refs()[0], 'p/b.jpg', 'moving past the start does nothing');
  set.move(a.id, 5);  assert.deepEqual(set.refs()[2], 'p/a.jpg');
  set.remove(old.id);
  assert.deepEqual(set.refs(), ['p/b.jpg', 'p/a.jpg']);
}
{
  // The limit counts every slot, including failed ones, and reports what was left out.
  const {set} = harness();
  const left = set.add(Array.from({length: 9}, (_, i) => ({name: 'f' + i})));
  assert.equal(left, 9 - (MAX_PHOTOS - 1));
  await settle(set);
  assert.equal(set.items.length, MAX_PHOTOS);
  assert.equal(set.add([{name: 'x'}]), 1);
}
{
  // A failure keeps the slot and its bytes; retry reuses the same idempotency key and does not recompress.
  const {set, uploads} = harness({failOnce: new Set(['a'])});
  set.add([{name: 'a'}]);
  await settle(set);
  const item = set.items[1];
  assert.equal(item.status, 'error'); assert.equal(item.reason, 'full'); assert.equal(set.failed(), true);
  assert.deepEqual(set.refs(), ['p/old.jpg']);
  set.retry(item.id);
  await settle(set);
  assert.equal(item.status, 'done'); assert.equal(set.failed(), false);
  assert.equal(uploads[0].key, uploads[1].key);
}
{
  // Removing a photo while it uploads drops its result.
  const gate = {};
  const upload = (blobs, {signal}) => new Promise((resolve, reject) => { gate.resolve = () => resolve({ref: 'p/late.jpg'}); signal.addEventListener('abort', () => { gate.aborted = true; reject(new PhotoError('aborted')); }); });
  const set = createPhotoSet({compress: async () => ({image: {}, thumb: {}, preview: {}}), upload});
  set.add([{name: 'a'}]);
  while (set.items[0].status !== 'uploading') await tick();
  set.remove(set.items[0].id);
  assert.equal(gate.aborted, true); assert.deepEqual(set.refs(), []); assert.equal(set.items.length, 0);
}
{
  // clear() cancels what is queued and what is uploading, so nothing uploads as the next user.
  const uploads = [];
  const gate = {};
  const upload = (blobs, {signal}) => new Promise((resolve, reject) => { uploads.push(blobs.image.name); signal.addEventListener('abort', () => { gate.aborted = true; reject(new PhotoError('aborted')); }); });
  const set = createPhotoSet({compress: async file => ({image: {name: file.name}, thumb: {}, preview: {}}), upload, initial: ['p/old.jpg']});
  set.add([{name: 'a'}, {name: 'b'}, {name: 'c'}]);
  while (set.items[1].status !== 'uploading') await tick();
  set.clear();
  assert.equal(gate.aborted, true); assert.deepEqual(set.items, []); assert.deepEqual(set.refs(), []);
  for (let i = 0; i < 20; i++) await tick();
  assert.deepEqual(uploads, ['a'], 'the queued photos never started');
  assert.equal(set.busy(), false);
}
console.log('PASS photos: sizes, paths, compression limits, upload failure mapping, photo set (order, limit, retry, remove)');
