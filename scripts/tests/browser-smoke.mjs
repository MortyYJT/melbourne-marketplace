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
  assert.match(await seller.locator('h1').textContent(), /Good things/);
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
  assert.ok(!(await seller.locator('#account-menu').isVisible()), 'Escape closes the account menu');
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

  // --- buyer on a phone: browse, sticky bar, offer, withdraw, offer again ----------------------------
  await register(buyer, 'buyer', '买家');
  await buyer.goto(`${base}/#/?category=furniture`);
  await buyer.locator('.card').first().waitFor();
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
