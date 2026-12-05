// Screenshots of the phase 2 views (sell, my listings, my deals as buyer and as seller, cancel confirmation)
// in Chinese, at 1440 and 390 px, light and dark. Data is created through the API on a local stack.
// Usage: PW_MODULE=/path/to/playwright-core node scripts/design-screens-phase2.mjs [base-url] [out-dir]
import {createRequire} from 'node:module';
import {mkdirSync, readdirSync} from 'node:fs';
import {homedir} from 'node:os';
import {join} from 'node:path';
import {uploadScene, pickerFiles} from './photo-fixtures.mjs';

const require = createRequire(import.meta.url);
const {chromium} = require(process.env.PW_MODULE || 'playwright-core');
const base = (process.argv[2] || 'http://localhost:8088').replace(/\/$/, '');
const out = process.argv[3] || 'docs/design/m6-screens/phase2';
const password = process.env.SCREENS_PASSWORD || 'local-screens-pass';
if (!['localhost', '127.0.0.1'].includes(new URL(base).hostname) && process.env.ALLOW_REMOTE_SCREENS !== '1') {
  console.error('Refusing to create test accounts and listings on a non-local site. Set ALLOW_REMOTE_SCREENS=1 to override.');
  process.exit(2);
}
mkdirSync(out, {recursive: true});

function chromiumPath() {
  if (process.env.CHROMIUM_PATH) return process.env.CHROMIUM_PATH;
  const cache = join(homedir(), 'Library/Caches/ms-playwright');
  const dir = readdirSync(cache).filter(n => /^chromium-\d+$/.test(n)).sort().pop();
  const sub = readdirSync(join(cache, dir)).find(n => n.startsWith('chrome-mac'));
  const app = readdirSync(join(cache, dir, sub)).find(n => n.endsWith('.app'));
  return join(cache, dir, sub, app, 'Contents/MacOS', app.replace(/\.app$/, ''));
}
async function api(path, method = 'GET', body, token) {
  const headers = {'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID()};
  if (token) headers.Authorization = `Bearer ${token}`;
  let response = await fetch(base + path, {method, headers, body: body === undefined ? undefined : JSON.stringify(body)});
  for (let wait = 0; response.status === 429 && wait < 6; wait++) {   // the gateway limits registrations to one per 10 s after a burst of 3
    await new Promise(resolve => setTimeout(resolve, 11_000));
    response = await fetch(base + path, {method, headers, body: body === undefined ? undefined : JSON.stringify(body)});
  }
  const data = await response.json();
  if (!response.ok) throw new Error(`${method} ${path} -> ${response.status} ${JSON.stringify(data)}`);
  return data;
}
async function account(name) {
  const email = `p2-${name}-${Date.now()}@example.test`;
  await api('/api/v1/auth/register', 'POST', {displayName: name, email, password});
  const tokens = await api('/api/v1/auth/login', 'POST', {email, password});
  const me = await api('/api/v1/users/me', 'GET', undefined, tokens.accessToken);
  return {token: tokens.accessToken, stored: {accessToken: tokens.accessToken, refreshToken: tokens.refreshToken, expiresAt: Date.now() + 14 * 60_000, id: me.id, name: me.displayName, email: me.email}};
}
async function listing(owner, title, category, priceCents, description, publish = true, hues = []) {
  const imageRefs = [];
  for (const hue of hues) imageRefs.push(await uploadScene(helper, base, owner.token, hue));
  const item = await api('/api/v1/listings', 'POST', {title, description, category, condition: 'GOOD', priceCents, suburb: 'Fitzroy', imageRefs: imageRefs.length ? imageRefs : ['static/no-photo.jpg']}, owner.token);
  if (publish) await api(`/api/v1/listings/${item.id}/publish`, 'POST', {expectedContentVersion: item.contentVersion}, owner.token);
  return item;
}

const browser = await chromium.launch({executablePath: chromiumPath()});
const helper = await (await browser.newContext()).newPage();   // draws the sample photos
// Uploads are rate limited per user (burst 12), so the sell screens with photos use two files each.
// Data: one seller, one buyer. Seller has a draft, an available listing, a reserved listing (trade waiting for payment)
// and an item with an open offer.
const seller = await account('小林'), buyer = await account('小周');
await listing(seller, '单人实木书桌', 'furniture', 9000, '草稿：还没拍好照片。', false);
await listing(seller, '折叠自行车', 'sports', 18000, '通勤用，折叠后可以放进后备箱。', true, [140, 170]);
const reserved = await listing(seller, '复古台灯', 'home', 3500, '黄铜底座，灯罩完好。', true, [40]);
const asked = await listing(seller, '儿童绘本一套', 'kids', 2200, '共十本，几乎全新。');
const first = await api(`/api/v1/listings/${reserved.id}/offers`, 'POST', {amountCents: 3200}, buyer.token);
await api(`/api/v1/offers/${first.id}/accept`, 'POST', {}, seller.token);
await api(`/api/v1/listings/${asked.id}/offers`, 'POST', {amountCents: 2000}, buyer.token);

const sizes = [['1440', {width: 1440, height: 900}, 1], ['390', {width: 390, height: 844}, 2]];
const problems = [];
for (const [label, viewport, scale] of sizes) {
  for (const theme of ['light', 'dark']) {
    const tag = `${label}-${theme}`;
    const shoot = async (name, who, hash, ready, after) => {
      const context = await browser.newContext({viewport, deviceScaleFactor: scale, colorScheme: theme, isMobile: label === '390', hasTouch: label === '390'});
      await context.addInitScript(session => localStorage.setItem('marketplace-session', JSON.stringify(session)), who.stored);
      const page = await context.newPage();
      page.on('console', m => { if (m.type() === 'error') problems.push(`[${name}-${tag}] ${m.text()}`); });
      page.on('pageerror', e => problems.push(`[${name}-${tag}] ${e.message}`));
      await page.goto(`${base}/?theme=${theme}${hash}`);
      await page.waitForSelector(ready);
      if (after) await after(page);
      await page.waitForTimeout(800);
      await page.screenshot({path: `${out}/${name}-${tag}.png`});
      await context.close();
    };
    await shoot('sell', seller, '#/sell', 'form input[name=title]', async page => {
      await page.fill('input[name=title]', '实木床头柜');
      await page.fill('textarea[name=description]', '两个抽屉，滑轨顺滑。可以自提，周末都在家。');
      await page.fill('input[name=price]', '60');
    });
    await shoot('sell-photos', seller, '#/sell', 'form input[name=title]', async page => {
      await page.fill('input[name=title]', '实木床头柜');
      await page.fill('textarea[name=description]', '两个抽屉，滑轨顺滑。可以自提，周末都在家。');
      await page.fill('input[name=price]', '60');
      await page.locator('input[type=file]').setInputFiles(await pickerFiles(helper, [25, 200]));
      await page.waitForFunction(() => document.querySelectorAll('.photo-tile').length === 2 && !document.querySelector('.photo-tile__state'));
      await page.locator('.photos').scrollIntoViewIfNeeded();   // the picker is below the fold on a phone
    });
    await shoot('mine', seller, '#/mine', '.row-card');
    await shoot('deals-buyer', buyer, '#/deals', '.deal');
    await shoot('deals-seller', seller, '#/deals?role=SELLER', '.deal .actions button');
    await shoot('cancel-confirm', buyer, '#/deals', '.deal', async page => { await page.locator('main .deal .actions button:has-text("取消交易")').first().click(); await page.waitForSelector('dialog[open]'); });
  }
}
await browser.close();
console.log(problems.length ? `PROBLEMS:\n${problems.join('\n')}` : 'phase 2 screens: no console errors');
