// Browser check of the product front end against a running stack (scripts/dev-up.sh), in Chinese (the default).
// Run:   mkdir -p /tmp/pw && (cd /tmp/pw && npm i playwright-core) \
//        && PW_MODULE=/tmp/pw/node_modules/playwright-core node scripts/tests/browser-smoke.mjs [base-url]
// A Chromium build must exist in the Playwright cache (or set CHROMIUM_PATH). Creates test accounts and listings
// with a random suffix; it never deletes anything.
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import {readdirSync, existsSync} from 'node:fs';
import {homedir} from 'node:os';
import {join} from 'node:path';
import zh from '../../web/app/i18n/zh-CN.js';

const require = createRequire(import.meta.url);
const {chromium} = require(process.env.PW_MODULE || 'playwright-core');
const base = (process.argv[2] || 'http://localhost:8088').replace(/\/$/, '');

function chromiumPath() {
  if (process.env.CHROMIUM_PATH) return process.env.CHROMIUM_PATH;
  const cache = join(homedir(), 'Library/Caches/ms-playwright');
  const dir = readdirSync(cache).filter(n => /^chromium-\d+$/.test(n)).sort().pop();
  const sub = readdirSync(join(cache, dir)).find(n => n.startsWith('chrome-mac'));
  const app = readdirSync(join(cache, dir, sub)).find(n => n.endsWith('.app'));
  return join(cache, dir, sub, app, 'Contents/MacOS', app.replace(/\.app$/, ''));
}

const browser = await chromium.launch({executablePath: chromiumPath()});
const errors = [];
async function open(viewport, mobile = false) {
  const context = await browser.newContext({viewport, deviceScaleFactor: 1, isMobile: mobile, hasTouch: mobile});
  const page = await context.newPage();
  page.on('pageerror', e => errors.push(e.message));
  page.on('console', m => { if (m.type() === 'error') errors.push(m.text()); });
  await page.addInitScript(() => document.addEventListener('securitypolicyviolation', e => console.error('CSP violation: ' + e.violatedDirective)));
  return page;
}
const seller = await open({width: 1280, height: 900});
const buyer = await open({width: 390, height: 844}, true);
const suffix = crypto.randomUUID().slice(0, 8);
const password = crypto.randomUUID();
const step = name => console.log('ok  ' + name);

// No stringified leftovers ("false", "undefined", "null", "NaN") may appear in what a visitor reads.
const clean = async (page, name) => assert.doesNotMatch(await page.locator('body').innerText(), /\b(false|undefined|null|NaN)\b/, `junk text on ${name}`);
const noOverflow = async (page, name) => { await clean(page, name); assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), `horizontal overflow on ${name}`); };

async function register(page, role, name) {
  await page.goto(`${base}/#/`);
  await page.getByRole('button', {name: zh['nav.signIn'], exact: true}).click();
  await page.getByRole('button', {name: zh['auth.register'], exact: true}).click();
  await page.getByLabel(zh['auth.displayName']).fill(`测试${name}`);
  await page.getByLabel(zh['auth.email']).fill(`smoke-${role}-${suffix}@example.test`);
  await page.getByLabel(zh['auth.password']).fill(password);
  await page.locator('dialog button[type=submit]').click();
  await page.locator('dialog').waitFor({state: 'detached'});
}

async function createListing(title, {publish = true} = {}) {
  await seller.goto(`${base}/#/sell`);
  await seller.getByLabel(zh['sell.title']).fill(title);
  await seller.getByLabel(zh['sell.description']).fill('冒烟测试商品。\n第二行。');
  await seller.getByLabel(zh['sell.price']).fill('50');
  await seller.getByRole('button', {name: publish ? zh['sell.publish'] : zh['sell.saveDraft'], exact: true}).click();
  await seller.waitForURL(publish ? '**#/listing/*' : '**#/mine');
}
const idOf = page => page.url().split('/listing/')[1];

try {
  // --- language: default Chinese, switch persists --------------------------------------------------
  await seller.goto(`${base}/`);
  assert.equal(await seller.locator('html').getAttribute('lang'), 'zh-CN');
  assert.equal((await seller.locator('h1').textContent()).trim(), zh['home.h1']);
  await seller.getByRole('button', {name: 'EN', exact: true}).click();
  assert.equal(await seller.locator('html').getAttribute('lang'), 'en');
  assert.match(await seller.locator('h1').textContent(), /second-hand, in person/);
  await seller.reload();
  assert.equal(await seller.locator('html').getAttribute('lang'), 'en');
  await seller.getByRole('button', {name: '中文', exact: true}).click();
  step('home page in Chinese, switch to English persists across reload');
  assert.equal(await seller.locator('footer a').count(), 0, 'the footer carries no links');
  assert.equal((await seller.context().request.get(`${base}/about.html`)).status(), 404, 'the removed about page is gone');

  // --- seller: account, draft, edit, publish ---------------------------------------------------------
  await register(seller, 'seller', '卖家');
  await seller.getByRole('button', {name: new RegExp(zh['nav.account'])}).click();
  assert.ok(await seller.getByRole('link', {name: zh['nav.deals']}).isVisible());
  await seller.keyboard.press('Escape');
  // The menu fades out, so it is out of reach at once (inert) and gone from the page when the fade ends.
  assert.ok(await seller.locator('#account-menu').evaluate(menu => menu.hidden && menu.inert), 'Escape closes the account menu');
  assert.equal(await seller.evaluate(() => document.activeElement.dataset.fid), 'account', 'focus returns to the menu button');
  await seller.locator('#account-menu').waitFor({state: 'hidden'});
  step('register, account menu opens and closes with the keyboard');

  const titleA = `冒烟椅子 ${suffix}`;
  await createListing(titleA, {publish: false});
  await seller.getByText(titleA).first().waitFor();
  await clean(seller, 'my listings');
  assert.ok(await seller.getByText(zh['status.DRAFT'], {exact: true}).first().isVisible());
  await seller.getByRole('link', {name: zh['mine.edit'], exact: true}).first().click();
  await seller.getByLabel(zh['sell.price']).fill('60');
  await seller.getByRole('button', {name: zh['sell.savePublish'], exact: true}).click();
  await seller.waitForURL('**#/listing/*');
  const listingA = idOf(seller);
  await seller.locator('.badge-slot', {hasText: zh['status.AVAILABLE']}).waitFor();
  step('draft saved, edited and published');

  const titleB = `<img src=x onerror=alert(1)> ${suffix}`;
  await createListing(titleB);
  const listingB = idOf(seller);
  assert.equal(await seller.locator('h1.detail__title').textContent(), titleB);
  assert.equal(await seller.locator('h1 img').count(), 0, 'listing title is text, not markup');
  step('markup in a title is shown as text');

  // --- photos: pick, compress in the browser, upload, reorder, remove, publish, gallery ---------------------------
  // The images are made in the page (canvas), so the test needs no files. The first one is large and carries a
  // fake EXIF/GPS segment, which must not reach the stored file.
  const makeImage = (width, height, type) => seller.evaluate(async ([w, h, mime]) => {
    const canvas = Object.assign(document.createElement('canvas'), {width: w, height: h});
    const g = canvas.getContext('2d');
    for (let i = 0; i < 400; i++) { g.fillStyle = `hsl(${(i * 37) % 360} 70% ${20 + (i % 50)}%)`; g.fillRect((i * 97) % w, (i * 53) % h, w / 4, h / 5); }
    const noise = g.getImageData(0, 0, w, h);                       // camera-like grain, so the file is large
    for (let i = 0; i < noise.data.length; i += 4) { const n = (i * 2654435761 >>> 24) % 48; noise.data[i] += n; noise.data[i + 1] += n; noise.data[i + 2] += n; }
    g.putImageData(noise, 0, 0);
    const blob = await new Promise(resolve => canvas.toBlob(resolve, mime, 0.95));
    return [...new Uint8Array(await blob.arrayBuffer())];
  }, [width, height, type]);
  const withGps = bytes => {                       // insert an APP1 segment with GPS text right after SOI
    const text = Buffer.from('Exif\0\0GPSLatitude=-37.8136;GPSLongitude=144.9631');
    const segment = Buffer.concat([Buffer.from([0xff, 0xe1, (text.length + 2) >> 8, (text.length + 2) & 0xff]), text]);
    return Buffer.concat([bytes.subarray(0, 2), segment, bytes.subarray(2)]);
  };
  const jpegBig = withGps(Buffer.from(await makeImage(3200, 2000, 'image/jpeg')));
  const pngWide = Buffer.from(await makeImage(2400, 1200, 'image/png'));
  const jpegTall = Buffer.from(await makeImage(1200, 2400, 'image/jpeg'));
  assert.ok(jpegBig.length > 300 * 1024, 'the test photo is bigger than the upload limit before compression');

  const photoTitle = `照片冒烟 ${suffix}`;
  await seller.goto(`${base}/#/sell`);
  await seller.getByLabel(zh['sell.title']).fill(photoTitle);
  await seller.getByLabel(zh['sell.description']).fill('带照片的商品。');
  await seller.getByLabel(zh['sell.price']).fill('80');
  await seller.locator('input[type=file]').setInputFiles([
    {name: 'big.jpg', mimeType: 'image/jpeg', buffer: jpegBig}, {name: 'wide.png', mimeType: 'image/png', buffer: pngWide},
    {name: 'tall.jpg', mimeType: 'image/jpeg', buffer: jpegTall}]);
  await seller.locator('.photo-tile').nth(2).waitFor();
  await seller.waitForFunction(() => document.querySelectorAll('.photo-tile').length === 3 && !document.querySelector('.photo-tile__state'));
  assert.equal(await seller.locator('.photo-tile__cover').count(), 1);
  assert.equal(await seller.locator('.photo-tile canvas').count(), 3, 'previews are canvases, not blob: images');
  await seller.getByRole('button', {name: zh['photo.moveLater'].replace('{n}', '1')}).click();     // wide.png becomes the cover
  await seller.getByRole('button', {name: zh['photo.remove'].replace('{n}', '3')}).click();         // drop the third
  assert.equal(await seller.locator('.photo-tile').count(), 2);
  assert.equal(await seller.locator('.photos .field__label .muted').textContent(), '2/6');
  // Switching language keeps the photos (and the typed text).
  await seller.getByRole('button', {name: 'EN', exact: true}).click();
  assert.equal(await seller.locator('.photo-tile').count(), 2);
  assert.equal(await seller.locator('.photo-tile__cover').textContent(), 'Cover');
  await seller.getByRole('button', {name: '中文', exact: true}).click();
  // More than six: only the room left is taken and the seller is told.
  await seller.locator('input[type=file]').setInputFiles(Array.from({length: 6}, (_, i) => ({name: `more${i}.jpg`, mimeType: 'image/jpeg', buffer: jpegTall})));
  await seller.waitForFunction(() => document.querySelectorAll('.photo-tile').length === 6 && !document.querySelector('.photo-tile__state'));
  assert.ok((await seller.locator('.photos [role=status]').textContent()).includes('6'));
  assert.ok(await seller.getByRole('button', {name: zh['photo.add']}).isDisabled(), 'no more photos once there are six');
  for (let n = 6; n > 2; n--) await seller.getByRole('button', {name: zh['photo.remove'].replace('{n}', String(n))}).click();
  assert.equal(await seller.locator('.photo-tile').count(), 2);
  await seller.getByRole('button', {name: zh['sell.publish'], exact: true}).click();
  await seller.waitForURL('**#/listing/*');
  const listingP = idOf(seller);
  const thumbs = seller.locator('.gallery__thumb');
  await thumbs.nth(1).waitFor();
  assert.equal(await thumbs.count(), 2);
  const hero = seller.locator('.gallery .photo--hero img');
  await seller.waitForFunction(() => document.querySelector('.gallery .photo--hero img')?.naturalWidth > 0);
  const firstSrc = await hero.getAttribute('src');
  assert.match(firstSrc, /^\/photos\/p\/[0-9a-f-]{36}\.jpg$/);
  const size = await hero.evaluate(img => [img.naturalWidth, img.naturalHeight]);
  assert.deepEqual(size, [1600, 800], 'the cover (2400x1200 png) was resized to a 1600 px long edge');
  await thumbs.nth(1).click();
  await seller.waitForFunction(old => document.querySelector('.gallery .photo--hero img')?.getAttribute('src') !== old && document.querySelector('.gallery .photo--hero img').naturalWidth > 0, firstSrc);
  assert.equal(await thumbs.nth(1).getAttribute('aria-pressed'), 'true');
  const stored = await seller.context().request.get(base + await hero.getAttribute('src'));
  assert.equal(stored.status(), 200);
  assert.equal(stored.headers()['content-type'], 'image/jpeg');
  assert.match(stored.headers()['cache-control'], /immutable/);
  assert.equal(stored.headers()['content-security-policy'], "default-src 'none'; sandbox");
  const bytes = await stored.body();
  assert.ok(bytes.length <= 300 * 1024 && bytes[0] === 0xff && bytes[1] === 0xd8);
  const gpsPhoto = await seller.context().request.get(base + firstSrc.replace('.jpg', '-t.jpg'));     // thumbnail of the cover
  assert.equal(gpsPhoto.status(), 200);
  assert.ok((await gpsPhoto.body()).length <= 40 * 1024);
  // Both stored photos (the PNG cover and big.jpg, which carried the GPS text) must be free of it.
  for (const src of [firstSrc, await hero.getAttribute('src')]) assert.ok(!(await (await seller.context().request.get(base + src)).body()).includes('GPSLatitude'), 'no GPS in stored photos');
  await seller.goto(`${base}/#/mine`);
  await seller.locator('.row-card', {hasText: photoTitle}).locator('img').waitFor();
  await seller.waitForFunction(() => [...document.querySelectorAll('.row-card img')].some(img => img.naturalWidth > 0 && /-t\.jpg$/.test(img.src)));
  step('photos: compress in the browser, upload with progress, reorder, remove, limit of six, gallery, no GPS stored');

  // A listing without photos still works: the card shows the category placeholder.
  assert.equal(await seller.locator('.row-card', {hasText: titleA}).locator('img').count(), 0);

  // --- buyer on a phone: browse, sticky bar, offer, withdraw, offer again ----------------------------
  await register(buyer, 'buyer', '买家');
  await buyer.goto(`${base}/#/?category=furniture`);
  await buyer.locator('.card').first().waitFor();
  await buyer.locator('.card', {hasText: photoTitle}).locator('img').waitFor();
  await buyer.waitForFunction(() => [...document.querySelectorAll('.card img')].some(img => img.naturalWidth > 0 && /-t\.jpg$/.test(img.src)));
  await noOverflow(buyer, 'home');
  await buyer.goto(`${base}/#/listing/${listingA}`);
  await buyer.locator('.panel').waitFor();
  await buyer.locator('.offer-bar[data-hidden=false]').waitFor();
  await noOverflow(buyer, 'detail');
  await buyer.locator('.offer-bar button').click();
  await buyer.locator('input[name=amount]').fill('55');
  await buyer.locator('.panel form button[type=submit]').click();
  await buyer.locator('.offer-state--waiting').waitFor();
  assert.ok(await buyer.locator('.offer-bar[data-hidden=true]').count(), 'offer bar hides once an offer is open');
  await buyer.getByRole('button', {name: zh['panel.withdraw']}).click();
  await buyer.locator('.offer-state--closed').waitFor();
  await buyer.locator('input[name=amount]').fill('58');
  await buyer.locator('.panel form button[type=submit]').click();
  await buyer.locator('.offer-state--waiting').waitFor();
  step('mobile: sticky bar, offer, withdraw, offer again');

  // --- seller accepts; listing shows reserved on both sides -------------------------------------------
  await seller.goto(`${base}/#/deals?role=SELLER`);
  await seller.getByRole('button', {name: zh['deals.accept']}).first().click();
  await seller.getByText(zh['tradeStatus.RESERVED']).first().waitFor();
  await clean(seller, 'my deals (seller)');
  await buyer.locator('.badge-slot', {hasText: zh['status.RESERVED']}).waitFor({timeout: 20000});
  assert.ok(await buyer.locator('.offer-bar[data-hidden=true]').count());
  step('seller accepts; buyer page shows reserved without reload');

  // --- buyer pays, both confirm, sold -----------------------------------------------------------------
  await buyer.goto(`${base}/#/deals`);
  await noOverflow(buyer, 'deals');
  await buyer.getByRole('button', {name: zh['deals.pay']}).click();
  await buyer.getByText(zh['tradeStatus.PAID_SIMULATED']).first().waitFor();
  await buyer.getByRole('button', {name: zh['deals.confirm']}).click();
  await seller.reload();
  await seller.getByText(zh['tradeStatus.PAID_SIMULATED']).first().waitFor();
  await seller.getByRole('button', {name: zh['deals.confirm']}).click();
  await seller.getByText(zh['tradeStatus.COMPLETED']).first().waitFor();
  await buyer.goto(`${base}/#/listing/${listingA}`);
  await buyer.locator('.badge-slot', {hasText: zh['status.SOLD']}).waitFor({timeout: 20000});
  step('mark as paid, two-sided handover, listing sold');

  // --- listing B: decline, offer again, accept, cancel with confirmation ------------------------------
  await buyer.goto(`${base}/#/listing/${listingB}`);
  await buyer.locator('.panel form button[type=submit]').click();
  await buyer.locator('.offer-state--waiting').waitFor();
  await seller.goto(`${base}/#/deals?role=SELLER`);
  await seller.getByRole('button', {name: zh['deals.reject']}).first().click();
  await buyer.reload();
  await buyer.locator('.offer-state--closed').waitFor();
  await buyer.locator('.panel form button[type=submit]').click();
  await buyer.locator('.offer-state--waiting').waitFor();
  await seller.reload();
  await seller.getByRole('button', {name: zh['deals.accept']}).first().click();
  await seller.getByText(zh['tradeStatus.RESERVED']).first().waitFor();
  await buyer.goto(`${base}/#/deals`);
  await buyer.locator('main').getByRole('button', {name: zh['deals.cancel']}).first().click();
  await buyer.locator('dialog').getByRole('button', {name: zh['confirm.cancelNo']}).click();   // "keep it" leaves the trade alone
  assert.ok(await buyer.getByText(zh['tradeStatus.RESERVED']).first().isVisible());
  await buyer.getByRole('button', {name: zh['deals.cancel']}).first().click();
  await buyer.locator('dialog').getByRole('button', {name: zh['confirm.cancelYes']}).click();
  await buyer.getByText(zh['tradeStatus.CANCELLED']).first().waitFor();
  step('decline, new offer, accept, cancel (confirmation honoured)');

  // --- layout and language on the remaining pages -----------------------------------------------------
  for (const hash of ['#/mine', '#/sell', '#/deals?role=SELLER']) { await buyer.goto(`${base}/${hash}`); await buyer.waitForTimeout(400); await noOverflow(buyer, hash); }
  await buyer.getByRole('button', {name: 'EN', exact: true}).click();
  await buyer.getByRole('heading', {level: 1}).waitFor();
  assert.equal(await buyer.locator('html').getAttribute('lang'), 'en');
  step('no horizontal overflow at 390 px; language switch redraws the current view');

  await seller.goto(`${base}/#/mine`);
  await seller.reload();
  await seller.keyboard.press('Tab');
  assert.equal(await seller.evaluate(() => document.activeElement.className), 'skip');
  await seller.keyboard.press('Enter');
  assert.equal(await seller.evaluate(() => location.hash), '#/mine', 'the skip link must not change the route');
  assert.equal(await seller.evaluate(() => document.activeElement.id), 'main');
  step('first Tab stop is the skip link; it moves focus to the content without leaving the page');

  // --- two tabs of one browser share the session and rotate the refresh token once -------------------------
  const shared = await browser.newContext({viewport: {width: 1280, height: 900}});
  const tabA = await shared.newPage(), tabB = await shared.newPage();
  const rotations = [];
  for (const tab of [tabA, tabB]) {
    tab.on('pageerror', e => errors.push(e.message));
    tab.on('response', r => { if (r.url().includes('/auth/refresh')) rotations.push(r.status()); });
  }
  await tabA.goto(`${base}/#/`); await tabB.goto(`${base}/#/`);
  await register(tabA, 'tabs', '标签');
  await tabB.locator('[data-fid=account]').waitFor({timeout: 5000});       // sign-in reaches the other tab without a reload
  await tabA.evaluate(() => { const k = 'marketplace-session', s = JSON.parse(localStorage.getItem(k)); s.expiresAt = Date.now() + 61_000; localStorage.setItem(k, JSON.stringify(s)); });
  await tabA.waitForTimeout(4000);                                           // both tabs' timers fire; one rotation, one adoption
  assert.deepEqual(rotations, [200], 'exactly one successful refresh across two tabs');
  const tokens = await Promise.all([tabA, tabB].map(tab => tab.evaluate(() => JSON.parse(localStorage.getItem('marketplace-session')).refreshToken)));
  assert.equal(tokens[0], tokens[1]);
  // A form in progress survives a language switch and a session that ends in another tab.
  await tabA.goto(`${base}/#/sell`);
  await tabA.getByLabel(zh['sell.title']).fill('别丢了我的输入');
  await tabA.getByRole('button', {name: 'EN', exact: true}).click();
  assert.equal(await tabA.locator('input[name=title]').inputValue(), '别丢了我的输入', 'typed text survives a language switch');
  assert.equal(await tabA.locator('html').getAttribute('lang'), 'en');
  await tabA.getByRole('button', {name: '中文', exact: true}).click();
  await tabB.locator('[data-fid=account]').click();
  await tabB.locator('#account-menu').getByRole('button', {name: zh['nav.signOut']}).click();
  await tabA.locator('.form-banner').waitFor({timeout: 5000});                       // "signed out" banner, form still there
  assert.equal(await tabA.locator('input[name=title]').inputValue(), '别丢了我的输入', 'typed text survives the session ending');
  // Another tab signs in as a different user: this tab must switch user, not keep showing the old one.
  await tabB.getByRole('button', {name: zh['nav.signIn'], exact: true}).click();
  await tabB.getByLabel(zh['auth.email']).fill(`smoke-seller-${suffix}@example.test`);
  await tabB.getByLabel(zh['auth.password']).fill(password);
  await tabB.locator('dialog button[type=submit]').click();
  await tabB.locator('[data-fid=account]').waitFor({timeout: 8000});
  await tabA.locator('[data-fid=account]').waitFor({timeout: 5000});
  assert.match(await tabA.locator('[data-fid=account]').getAttribute('aria-label'), /测试卖家/, 'user switch reaches the other tab');
  assert.equal(await tabA.locator('input[name=title]').inputValue(), '', 'a different user gets a fresh form, not the previous user\'s');
  step('form survives language switch and a signed-out session; user switch propagates');
  await tabA.locator('[data-fid=account]').click();
  await tabA.locator('#account-menu').getByRole('button', {name: zh['nav.signOut']}).click();
  await tabB.getByRole('button', {name: zh['nav.signIn'], exact: true}).waitFor({timeout: 5000});   // sign-out reaches the other tab too
  step('two tabs: sign-in and sign-out propagate; one refresh rotation, no token reuse');
  await shared.close();

  assert.deepEqual(errors, []);
  console.log('PASS browser smoke: i18n, sell/edit/publish, offers, accept/decline/withdraw, pay, handover, cancel, XSS text, mobile layout; no JS/CSP errors');
} catch (error) {
  console.error('FAIL', error.message, errors.length ? '\nbrowser errors: ' + errors.join(' | ') : '');
  await seller.screenshot({path: '/tmp/smoke-seller.png'}).catch(() => {});
  await buyer.screenshot({path: '/tmp/smoke-buyer.png'}).catch(() => {});
  process.exitCode = 1;
} finally {
  await browser.close();
}
