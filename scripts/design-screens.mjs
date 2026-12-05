// Screenshots + behaviour checks for the M6 front end, against a running local stack (scripts/dev-up.sh).
// Usage: PW_MODULE=/path/to/node_modules/playwright-core node scripts/design-screens.mjs [base-url] [out-dir]
// Run scripts/seed-dev-data.py first: the dev seller's listings are the ones the script photographs and accepts offers on.
// Needs a Chromium build in the Playwright cache; override with CHROMIUM_PATH.
import {createRequire} from 'node:module';
import {mkdirSync, readdirSync, existsSync} from 'node:fs';
import {homedir} from 'node:os';
import {join} from 'node:path';
import {uploadScene} from './photo-fixtures.mjs';

const require = createRequire(import.meta.url);
const {chromium} = require(process.env.PW_MODULE || 'playwright-core');
const base = (process.argv[2] || 'http://localhost:8088').replace(/\/$/, '');
const out = process.argv[3] || 'docs/design/m6-screens';
const sellerPassword = process.env.DEV_SELLER_PASSWORD || 'local-dev-seller-pass';   // same default as scripts/seed-dev-data.py
const testPassword = process.env.SCREENS_PASSWORD || 'local-screens-pass';   // for the throwaway buyer accounts it registers
const host = new URL(base).hostname;
if (!['localhost', '127.0.0.1'].includes(host) && process.env.ALLOW_REMOTE_SCREENS !== '1') {
  console.error('Refusing to register test accounts and offers on a non-local site. Set ALLOW_REMOTE_SCREENS=1 to override.');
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
  const response = await fetch(base + path, {method, headers, body: body === undefined ? undefined : JSON.stringify(body)});
  return response.json();
}

const sizes = [['1440', {width: 1440, height: 900}, 1], ['390', {width: 390, height: 844}, 2]];
const themes = ['light', 'dark'];
const browser = await chromium.launch({executablePath: chromiumPath()});
const seller = await api('/api/v1/auth/login', 'POST', {email: process.env.DEV_SELLER_EMAIL || 'dev-seller@example.test', password: sellerPassword});
if (!seller.accessToken) { console.error('Dev seller cannot sign in: run scripts/seed-dev-data.py first.'); process.exit(2); }
// Showcase listings with photos (1 to 4 each), so the home grid and the detail gallery show real pictures next to the seeded placeholders.
{
  const helper = await (await browser.newContext()).newPage();
  const showcase = [['实木餐桌', 'furniture', 28000, 20], ['折叠自行车', 'sports', 18000, 140], ['复古台灯', 'home', 3500, 40], ['儿童绘本一套', 'kids', 2200, 300], ['二手相机', 'electronics', 42000, 210], ['羊毛大衣', 'clothing', 9000, 10]];
  for (const [n, [title, category, priceCents, hue]] of showcase.entries()) {
    const imageRefs = [];
    for (let i = 0; i < Math.min(4, 1 + n % 4); i++) imageRefs.push(await uploadScene(helper, base, seller.accessToken, (hue + i * 25) % 360));
    const item = await api('/api/v1/listings', 'POST', {title, description: '成色良好，可以自提，欢迎来看。', category, condition: 'GOOD', priceCents, suburb: 'Carlton', imageRefs}, seller.accessToken);
    await api(`/api/v1/listings/${item.id}/publish`, 'POST', {expectedContentVersion: item.contentVersion}, seller.accessToken);
  }
  await helper.context().close();
}
const listings = (await api('/api/v1/listings/mine?size=100', 'GET', undefined, seller.accessToken)).items.filter(i => i.status === 'AVAILABLE');   // the script accepts offers as this seller
if (!listings.length) { console.error('The dev seller has no available listings: run scripts/seed-dev-data.py first.'); process.exit(2); }
const problems = [];
const refreshCalls = [];
let index = 0;

for (const [label, viewport, scale] of sizes) {
  for (const theme of themes) {
    const item = listings[index++ % listings.length];
    const context = await browser.newContext({viewport, deviceScaleFactor: scale, colorScheme: theme, isMobile: label === '390', hasTouch: label === '390'});
    const page = await context.newPage();
    const tag = `${label}-${theme}`;
    page.on('console', m => { if (['error', 'warning'].includes(m.type())) problems.push(`[${tag}] console ${m.type()}: ${m.text()}`); });
    page.on('pageerror', e => problems.push(`[${tag}] pageerror: ${e.message}`));
    if (process.env.DEBUG_NET) page.on('response', r => { if (r.status() >= 400) console.log('HTTP', r.status(), r.url()); });
    page.on('request', r => { if (r.url().includes('/auth/refresh')) refreshCalls.push(tag); });
    const shot = async name => { if (['offer', 'trade'].includes(name)) await page.locator('.panel').scrollIntoViewIfNeeded(); return page.screenshot({path: `${out}/${name}-${tag}.png`}); };
    const settle = () => page.waitForTimeout(700); // let entry animations finish

    await page.goto(`${base}/?theme=${theme}#/`);
    await page.waitForSelector('.card');
    await settle();
    await shot('home');

    await page.goto(`${base}/?theme=${theme}#/listing/${item.id}`);
    await page.waitForSelector('.panel');
    await settle();
    await shot('detail');

    // Sign-in dialog (opened from the offer panel), then a real registration.
    await page.click('.panel button.btn--primary');
    await page.waitForSelector('dialog[open]');
    await settle();
    await shot('signin');
    await page.click('dialog .tabs button:nth-child(2)');
    const email = `buyer-${Date.now()}-${index}@example.test`;
    await page.fill('dialog input[name=displayName]', 'Alex Buyer');
    await page.fill('dialog input[name=email]', email);
    await page.fill('dialog input[name=password]', testPassword);
    await page.click('dialog button[type=submit]');
    await page.waitForSelector('dialog', {state: 'detached'});
    await page.waitForSelector('input[name=amount]');
    await page.fill('input[name=amount]', String(Math.max(1, Math.round(item.priceCents / 100) - 5)));
    await page.click('.panel form button[type=submit]');
    await page.waitForSelector('.offer-state--waiting');
    await page.waitForTimeout(5200); // let the toasts leave
    await shot('offer');

    // Silent refresh: pretend the access token is nearly expired and wait for the timer to rotate it.
    await page.evaluate(() => {
      const s = JSON.parse(localStorage.getItem('marketplace-session'));
      s.expiresAt = Date.now() + 61_000; localStorage.setItem('marketplace-session', JSON.stringify(s));
    });
    await page.reload();
    await page.waitForSelector('.offer-state--waiting');
    await page.waitForTimeout(2500);

    // Trade status refresh: the seller accepts out of band; the open page should pick it up on its own.
    {
      const offers = await api(`/api/v1/offers/mine?role=SELLER&listingId=${item.id}`, 'GET', undefined, seller.accessToken);
      const open = offers.items.find(o => o.status === 'OPEN');
      if (open) await api(`/api/v1/offers/${open.id}/accept`, 'POST', {}, seller.accessToken);
      const started = Date.now();
      await page.waitForSelector('.panel .offer-state:not(.offer-state--waiting)', {timeout: 30000});
      console.log(`[${tag}] trade status appeared after ${Math.round((Date.now() - started) / 1000)} s without reloading`);
      // No contradictory states: the listing badge and the sticky bar must agree with the trade.
      const badge = (await page.textContent('.badge-slot')).trim();
      if (badge !== '已预订') problems.push(`[${tag}] listing badge says "${badge}" while the trade is reserved`);
      if (await page.locator('.offer-bar[data-hidden=false]').count()) problems.push(`[${tag}] offer bar still visible during a trade`);
      await settle();
      await shot('trade');
    }
    await context.close();
  }
}
// English screens
for (const [name, viewport, scale, path] of [['home-1440-light-en', {width: 1440, height: 900}, 1, '#/'], ['detail-390-light-en', {width: 390, height: 844}, 2, `#/listing/${listings[listings.length - 1].id}`]]) {
  const context = await browser.newContext({viewport, deviceScaleFactor: scale, colorScheme: 'light', isMobile: scale === 2, hasTouch: scale === 2});
  const page = await context.newPage();
  page.on('console', m => { if (['error', 'warning'].includes(m.type())) problems.push(`[${name}] console ${m.type()}: ${m.text()}`); });
  await page.goto(`${base}/?theme=light&lang=en${path}`);
  await page.waitForSelector(path === '#/' ? '.card' : '.panel');
  await page.waitForTimeout(700);
  await page.screenshot({path: `${out}/${name}.png`});
  await context.close();
}
await browser.close();
console.log(`silent refresh calls observed: ${refreshCalls.length} (${refreshCalls.join(', ')})`);
console.log(problems.length ? `PROBLEMS:\n${problems.join('\n')}` : 'no console errors or CSP violations');
