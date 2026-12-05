// Listing photos for screenshots and tests, uploaded through the real API like a browser would (a full-size JPEG plus a
// thumbnail): synthetic ones drawn on a canvas inside a Playwright page (no image library needed), and the real sample
// photos in scripts/sample-photos/ (already within the M6-02 limits) for screenshots that should look like the site.
import {readFileSync} from 'node:fs';

const SAMPLES = new URL('./sample-photos/', import.meta.url);
async function scene(page, {width, height, hue, quality}) {
  return Buffer.from(await page.evaluate(async ([w, h, hue, quality]) => {
    const canvas = Object.assign(document.createElement('canvas'), {width: w, height: h});
    const g = canvas.getContext('2d');
    const sky = g.createLinearGradient(0, 0, 0, h);
    sky.addColorStop(0, `hsl(${hue} 45% 82%)`); sky.addColorStop(1, `hsl(${hue} 30% 94%)`);
    g.fillStyle = sky; g.fillRect(0, 0, w, h);
    g.fillStyle = `hsl(${hue} 20% 70%)`; g.fillRect(0, h * 0.72, w, h * 0.28);                       // floor
    g.fillStyle = `hsl(${(hue + 30) % 360} 55% 38%)`; g.fillRect(w * 0.22, h * 0.42, w * 0.56, h * 0.26);   // the item
    g.fillStyle = `hsl(${(hue + 30) % 360} 55% 30%)`; g.fillRect(w * 0.26, h * 0.68, w * 0.05, h * 0.12); g.fillRect(w * 0.69, h * 0.68, w * 0.05, h * 0.12);
    g.fillStyle = `hsl(${(hue + 200) % 360} 60% 80%)`; g.beginPath(); g.arc(w * 0.82, h * 0.2, h * 0.09, 0, 7); g.fill();   // window light
    const blob = await new Promise(resolve => canvas.toBlob(resolve, 'image/jpeg', quality));
    return [...new Uint8Array(await blob.arrayBuffer())];
  }, [width, height, hue, quality]));
}

async function upload(base, token, image, thumb) {
  const form = new FormData();
  form.append('image', new Blob([image], {type: 'image/jpeg'}), 'image.jpg');
  form.append('thumb', new Blob([thumb], {type: 'image/jpeg'}), 'thumb.jpg');
  const key = crypto.randomUUID();   // the same key on every attempt, so a retry is the same upload
  let response;
  for (let attempt = 0; attempt < 30; attempt++) {
    response = await fetch(`${base}/api/v1/photos`, {method: 'POST', headers: {Authorization: `Bearer ${token}`, 'Idempotency-Key': key}, body: form});
    if (response.status !== 429) break;   // the upload bucket is per user: wait as the server asks
    await new Promise(resolve => setTimeout(resolve, Number(response.headers.get('Retry-After') || 1) * 1000));
  }
  if (response.status !== 201) throw new Error(`photo upload failed: ${response.status} ${await response.text()}`);
  return (await response.json()).ref;
}

/** Uploads one synthetic photo as `token`'s user and returns its ref. */
export async function uploadScene(page, base, token, hue) {
  return upload(base, token, await scene(page, {width: 1200, height: 900, hue, quality: 0.8}), await scene(page, {width: 400, height: 300, hue, quality: 0.7}));
}

/** Uploads the sample photo `stem` (for example `table-1`) as `token`'s user and returns its ref. */
export async function uploadSample(base, token, stem) {
  return upload(base, token, readFileSync(new URL(`${stem}.jpg`, SAMPLES)), readFileSync(new URL(`${stem}-t.jpg`, SAMPLES)));
}

/** Sample photos as files for an <input type=file> (the browser still compresses them before upload). */
export function sampleFiles(stems) {
  return stems.map(stem => ({name: `${stem}.jpg`, mimeType: 'image/jpeg', buffer: readFileSync(new URL(`${stem}.jpg`, SAMPLES))}));
}

/** Files for an <input type=file>, as Playwright's setInputFiles takes them (large, so the browser must compress). */
export async function pickerFiles(page, hues) {
  return Promise.all(hues.map(async (hue, i) => ({name: `photo-${i}.jpg`, mimeType: 'image/jpeg', buffer: await scene(page, {width: 2800, height: 2100, hue, quality: 0.95})})));
}
