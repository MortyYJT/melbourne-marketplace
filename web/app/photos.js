// Listing photos in the browser (ADR-013): shrink on the phone, upload one photo at a time, keep the list in order.
// No imports from the app, so it runs under Node for tests; the sell form injects the real `compress` and `upload`.

export const MAX_PHOTOS = 6;
export const LIMITS = {longEdge: 1600, imageBytes: 300 * 1024, thumbEdge: 400, thumbBytes: 40 * 1024};
const QUALITIES = {image: [0.82, 0.72, 0.62, 0.52], thumb: [0.7, 0.55, 0.4]};

/** A failure with a stable `reason` that maps to a text: decode, tooBig, rejected, quota, full, rate, auth, network, generic. */
export class PhotoError extends Error {
  constructor(reason) { super(reason); this.reason = reason; }
}

export function fitWithin(width, height, longEdge) {
  const scale = Math.min(1, longEdge / Math.max(width, height));
  return {width: Math.max(1, Math.round(width * scale)), height: Math.max(1, Math.round(height * scale))};
}

/** Only refs this site serves are shown as photos: uploaded `p/<uuid>.jpg` and shipped `static/<name>.jpg`. */
const REF = /^(p|static)\/[A-Za-z0-9][A-Za-z0-9_-]*\.jpg$/;
export const PLACEHOLDER_REF = 'static/no-photo.jpg';
export const isUploadedRef = ref => /^p\/[0-9a-f-]{36}\.jpg$/.test(ref);
export const photoPath = ref => (REF.test(ref) && ref !== PLACEHOLDER_REF ? `/photos/${ref}` : null);
export const thumbPath = ref => { const path = photoPath(ref); return path && path.replace(/\.jpg$/, '-t.jpg'); };

function canvasToBlob(canvas, quality) {
  return new Promise((resolve, reject) => canvas.toBlob(blob => (blob ? resolve(blob) : reject(new PhotoError('decode'))), 'image/jpeg', quality));
}

/** Draws the bitmap at the given long edge on a white canvas (JPEG has no transparency) and encodes it. */
async function encodeUnder(bitmap, {edge, maxBytes, qualities, canvasFactory}) {
  for (let shrink = 0; shrink < 4; shrink++, edge = Math.round(edge * 0.8)) {
    const {width, height} = fitWithin(bitmap.width, bitmap.height, edge);
    const canvas = canvasFactory(width, height);
    const context = canvas.getContext('2d');
    context.fillStyle = '#fff';
    context.fillRect(0, 0, width, height);
    context.imageSmoothingQuality = 'high';
    context.drawImage(bitmap, 0, 0, width, height);
    for (const quality of qualities) {
      const blob = await canvasToBlob(canvas, quality);
      if (blob.size <= maxBytes) return {blob, canvas, width, height};
    }
  }
  throw new PhotoError('tooBig');
}

const documentCanvas = (width, height) => Object.assign(document.createElement('canvas'), {width, height});

/**
 * Turns a picked file into the two JPEGs the server expects. The file is always re-encoded, even a small one: the
 * canvas applies the camera's rotation (`imageOrientation: 'from-image'`) and leaves out EXIF/GPS.
 * @returns {{image: Blob, thumb: Blob, width: number, height: number, preview: HTMLCanvasElement}}
 *   `preview` is the thumbnail canvas, shown as is: a canvas needs no `blob:` image source, so the CSP stays strict.
 */
export async function compress(file, {decode = (f, o) => createImageBitmap(f, o), canvasFactory = documentCanvas} = {}) {
  let bitmap;
  try { bitmap = await decode(file, {imageOrientation: 'from-image'}); }
  catch { throw new PhotoError('decode'); }
  try {
    const image = await encodeUnder(bitmap, {edge: LIMITS.longEdge, maxBytes: LIMITS.imageBytes, qualities: QUALITIES.image, canvasFactory});
    const thumb = await encodeUnder(bitmap, {edge: LIMITS.thumbEdge, maxBytes: LIMITS.thumbBytes, qualities: QUALITIES.thumb, canvasFactory});
    return {image: image.blob, thumb: thumb.blob, width: image.width, height: image.height, preview: thumb.canvas};
  } finally { bitmap.close?.(); }
}

/** Maps a failed upload (HTTP status and problem code) to a PhotoError. */
export function uploadFailure(status, code) {
  if (status === 413) return new PhotoError('tooBig');
  if (status === 415 || code === 'UNPROCESSABLE_CONTENT') return new PhotoError('rejected');
  if (code === 'PHOTO_QUOTA_EXCEEDED') return new PhotoError('quota');
  if (status === 507 || code === 'PHOTO_STORAGE_FULL') return new PhotoError('full');
  if (status === 429) return new PhotoError('rate');
  if (status === 401) return new PhotoError('auth');
  return new PhotoError('generic');
}

/**
 * POST one photo with upload progress (fetch cannot report it). `token` is read at call time; the caller retries once
 * after a 401 with a refreshed token and the same `key`, which the server treats as the same upload.
 */
export function uploadPhoto({image, thumb}, {token, key, onProgress = () => {}, signal, xhrFactory = () => new XMLHttpRequest()}) {
  return new Promise((resolve, reject) => {
    const xhr = xhrFactory();
    const form = new FormData();
    form.append('image', image, 'image.jpg');
    form.append('thumb', thumb, 'thumb.jpg');
    xhr.open('POST', '/api/v1/photos');
    xhr.setRequestHeader('Accept', 'application/json, application/problem+json');
    xhr.setRequestHeader('Authorization', `Bearer ${token}`);
    xhr.setRequestHeader('Idempotency-Key', key);
    xhr.setRequestHeader('X-Correlation-Id', crypto.randomUUID());
    xhr.upload.onprogress = event => { if (event.lengthComputable) onProgress(event.loaded / event.total); };
    xhr.onerror = xhr.ontimeout = () => reject(new PhotoError('network'));
    xhr.onabort = () => reject(new PhotoError('aborted'));
    xhr.onload = () => {
      let data = null;
      try { data = JSON.parse(xhr.responseText || 'null'); } catch { /* not JSON: treated by status */ }
      if (xhr.status >= 200 && xhr.status < 300 && data?.ref) resolve(data);
      else reject(uploadFailure(xhr.status, data?.code));
    };
    signal?.addEventListener('abort', () => xhr.abort(), {once: true});
    xhr.send(form);
  });
}

let nextId = 1;

/**
 * The photos of one listing form: existing refs plus files being compressed and uploaded, in the order the seller
 * wants. Files are handled one after another, which keeps memory low and stays inside the upload rate limit.
 * `compress(file)` and `upload({image, thumb}, {key, onProgress, signal})` are injected.
 */
export function createPhotoSet({compress: shrink, upload, initial = [], max = MAX_PHOTOS}) {
  const items = initial.map(ref => ({id: nextId++, ref, status: 'done'}));
  const listeners = new Set();
  const emit = () => listeners.forEach(listener => listener());
  let queue = Promise.resolve();

  async function process(item) {
    if (item.removed) return;
    try {
      if (!item.image) {
        item.status = 'compressing'; emit();
        Object.assign(item, await shrink(item.file));
      }
      if (item.removed) return;
      item.status = 'uploading'; item.progress = 0; item.controller = new AbortController(); emit();
      const stored = await upload({image: item.image, thumb: item.thumb}, {key: item.key, signal: item.controller.signal,
        onProgress: value => { item.progress = value; emit(); }});
      if (item.removed) return;
      Object.assign(item, {ref: stored.ref, status: 'done', image: null, thumb: null, file: null});
    } catch (error) {
      if (item.removed) return;
      item.status = 'error'; item.reason = error instanceof PhotoError ? error.reason : 'generic';
    }
    emit();
  }
  const enqueue = item => { item.status = 'queued'; queue = queue.then(() => process(item)); };

  return {
    items,
    max,
    subscribe(listener) { listeners.add(listener); return () => listeners.delete(listener); },
    /** Adds files up to the limit; returns how many were left out. */
    add(files) {
      const room = Math.max(0, max - items.length);
      for (const file of [...files].slice(0, room)) {
        const item = {id: nextId++, file, key: crypto.randomUUID(), status: 'queued'};
        items.push(item);
        enqueue(item);
      }
      emit();
      return Math.max(0, files.length - room);
    },
    remove(id) {
      const index = items.findIndex(item => item.id === id);
      if (index < 0) return;
      const [item] = items.splice(index, 1);
      item.removed = true;
      item.controller?.abort();
      emit();
    },
    /** Drops every photo and cancels queued and running uploads (the signed-in user changed: nothing may upload as the new one). */
    clear() {
      for (const item of items.splice(0)) { item.removed = true; item.controller?.abort(); }
      emit();
    },
    move(id, delta) {
      const from = items.findIndex(item => item.id === id), to = from + delta;
      if (from < 0 || to < 0 || to >= items.length) return;
      items.splice(to, 0, ...items.splice(from, 1));
      emit();
    },
    /** Tries a failed photo again (same idempotency key, same bytes once they were made). */
    retry(id) {
      const item = items.find(entry => entry.id === id);
      if (item?.status !== 'error') return;
      item.reason = null;
      enqueue(item);
      emit();
    },
    refs: () => items.filter(item => item.status === 'done').map(item => item.ref),
    busy: () => items.some(item => ['queued', 'compressing', 'uploading'].includes(item.status)),
    failed: () => items.some(item => item.status === 'error')
  };
}
