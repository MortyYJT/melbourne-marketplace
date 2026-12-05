// Renders the PNG icons in web/icons/ from the mark in web/icons/favicon.svg (the source of truth).
// Usage: PW_MODULE=/path/to/node_modules/playwright-core node scripts/make-icons.mjs
// Needs a Chromium build in the Playwright cache; override with CHROMIUM_PATH.
//   favicon-32.png        transparent, light-theme ink (browsers without SVG favicons)
//   apple-touch-icon.png  180 px on white: iOS fills transparency with black, so this one is opaque
//   icon-192.png, icon-512.png  on white with the mark inside the maskable safe zone (web app manifest)
import {createRequire} from 'node:module';
import {readFileSync, readdirSync} from 'node:fs';
import {homedir} from 'node:os';
import {join} from 'node:path';

const require = createRequire(import.meta.url);
const {chromium} = require(process.env.PW_MODULE || 'playwright-core');
const dir = 'web/icons';
const path = readFileSync(join(dir, 'favicon.svg'), 'utf8').match(/<path[^>]*>/)[0];
const INK = '#1a1c1f';

function chromiumPath() {
  if (process.env.CHROMIUM_PATH) return process.env.CHROMIUM_PATH;
  const cache = join(homedir(), 'Library/Caches/ms-playwright');
  const build = readdirSync(cache).filter(n => /^chromium-\d+$/.test(n)).sort().pop();
  const sub = readdirSync(join(cache, build)).find(n => n.startsWith('chrome-mac'));
  const app = readdirSync(join(cache, build, sub)).find(n => n.endsWith('.app'));
  return join(cache, build, sub, app, 'Contents/MacOS', app.replace(/\.app$/, ''));
}

// [file, pixel size, background or null for transparent, share of the canvas the 24-unit mark box fills]
const ICONS = [['favicon-32.png', 32, null, 1], ['apple-touch-icon.png', 180, '#ffffff', 0.72],
  ['icon-192.png', 192, '#ffffff', 0.62], ['icon-512.png', 512, '#ffffff', 0.62]];

const browser = await chromium.launch({executablePath: chromiumPath()});
for (const [file, size, background, share] of ICONS) {
  const page = await browser.newPage({viewport: {width: size, height: size}, deviceScaleFactor: 1});
  const box = Math.round(size * share), offset = (size - box) / 2;
  await page.setContent(`<body style="margin:0;background:${background ?? 'transparent'}">
    <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="${box}" height="${box}" fill="${INK}"
      style="position:absolute;left:${offset}px;top:${offset}px">${path}</svg></body>`);
  await page.screenshot({path: join(dir, file), omitBackground: background === null});
  await page.close();
  console.log(`${file} ${size}x${size}`);
}
await browser.close();
