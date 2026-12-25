// Run against the read-only demo with playwright-core and axe-core available to Node.
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';

const require = createRequire(import.meta.url);
const {chromium} = require(process.env.PW_MODULE || 'playwright-core');
const axe = require(process.env.AXE_MODULE || 'axe-core');
const browser = await chromium.launch({executablePath: process.env.CHROMIUM_PATH});
const base = process.argv[2] || 'http://127.0.0.1:8000/demo.html?preview';
const failures = [];

async function contrast(page, name) {
  await page.evaluate(() => Promise.all(document.getAnimations().map(a => a.finished.catch(() => {}))));
  const violations = await page.evaluate(async () => {
    const result = await window.axe.run({runOnly: ['color-contrast']});
    return result.violations.flatMap(v => v.nodes.map(n => n.target.join(' ') + ' ' + n.failureSummary));
  });
  if (violations.length) failures.push([name, violations.length, ...violations.slice(0, 3)]);
}

// Keep account checks local even when the preview is served by a full stack.
async function checkProfile(page, colorScheme) {
  const url = new URL(base);
  url.search = '';
  url.hash = 'login';
  const responses = {
    '/auth/login': {expiresAt: new Date(Date.now() + 60000).toISOString()},
    '/users/me': {displayName: '校园买家', email: 'buyer@example.invalid'},
    '/users/me/contacts': [{channel: 'WECHAT', value: 'campus-demo'}],
    '/users/me/risk': {count30Days: 1, threshold: 3},
    '/suburbs': [], '/categories': [], '/notifications': {items: []}, '/favorites': {items: []}
  };
  await page.route('**/api/v1/**', route => {
    const path = new URL(route.request().url()).pathname.slice('/api/v1'.length);
    return route.fulfill({json: responses[path]});
  });
  await page.goto(url.href);
  await page.fill('[name=email]', responses['/users/me'].email);
  await page.fill('[name=password]', crypto.randomUUID());
  await page.locator('.auth button').click();
  await page.locator('.profile').waitFor();
  await contrast(page, colorScheme + ' account');
  const background = element => getComputedStyle(element).backgroundColor;
  const brand = await page.locator('.search .btn').evaluate(background);
  const saves = page.locator('.profile form button[type=submit]');
  assert.equal(await saves.count(), 2);
  for (const action of await saves.all()) assert.equal(await action.evaluate(background), brand);
  assert.equal(await page.locator('.profile-links a svg').count(), 4);
  await page.selectOption('[name=channel]', 'EMAIL');
  assert.equal(await page.inputValue('[name=value]'), '');
  await page.selectOption('[name=channel]', 'WECHAT');
  assert.equal(await page.inputValue('[name=value]'), 'campus-demo');
  await page.locator('.profile-links a[href="#favorites"]').click();
  await page.getByText('还没有收藏商品').waitFor();
  assert.equal(await page.locator('#nav [aria-current=page]').getAttribute('href'), '#account');
}

try {
  for (const colorScheme of ['dark', 'light']) {
    const page = await browser.newPage({colorScheme, viewport: {width: 1440, height: 968}});
    page.setDefaultTimeout(5000);
    await page.addInitScript(axe.source);
    await page.addInitScript(() => {
      window.motion = [];
      document.addEventListener('transitionstart', e => {
        if (e.propertyName === 'grid-template-rows') window.motion.push('filters');
      });
      document.addEventListener('animationstart', e => window.motion.push(e.animationName));
    });
    await page.goto(base);
    await page.locator('.card').first().waitFor();
    const logo = page.locator('.brand img');
    await logo.evaluate(img => img.decode());
    assert.equal(await logo.getAttribute('src'), 'demo/bag.svg');
    assert.equal(await page.locator('link[rel="icon"]').getAttribute('href'), await logo.getAttribute('src'));
    const opposite = colorScheme === 'dark' ? 'light' : 'dark';
    const scheme = () => page.evaluate(() => getComputedStyle(document.documentElement).colorScheme);
    assert.equal(await scheme(), colorScheme);
    await page.locator('#theme').click();
    assert.equal(await scheme(), opposite);
    await page.locator('#theme').click();
    assert.equal(await scheme(), colorScheme);
    await page.locator('.toggle').click();
    await contrast(page, colorScheme + ' market');
    const drawer = page.locator('.filter-drawer');
    assert.ok((await drawer.boundingBox()).height > 0);
    await page.locator('.toggle').click();
    await page.waitForFunction(() => document.querySelector('.filter-drawer').offsetHeight === 0);
    assert.equal(await page.locator('.toggle').getAttribute('aria-expanded'), 'false');
    const sofa = page.locator('a[href="#sample/sofa"]');
    const mode = await sofa.locator('.mode').innerText();
    await sofa.click();
    assert.equal(await page.locator('.detail__price .mode').innerText(), mode);
    await page.getByRole('button', {name: '下一张照片'}).click();
    assert.equal(await page.locator('.count').innerText(), '2 / 2');
    await page.getByRole('button', {name: '上一张照片'}).click();
    assert.equal(await page.locator('.count').innerText(), '1 / 2');
    await page.locator('.gallery__thumb').last().click();
    await contrast(page, colorScheme + ' detail');
    await page.locator('.enlarge').click();
    await page.getByText('下一张').click();
    await page.keyboard.press('Escape');
    await page.locator('a[href="#sell"]').click();
    await page.locator('.sell-preview').waitFor();
    await contrast(page, colorScheme + ' editor');
    await page.locator('[name=photo]').setInputFiles(['web/demo/photos/sofa.jpg', 'web/demo/photos/sofa-2.jpg']);
    await page.getByRole('button', {name: '设为封面'}).click();
    assert.equal(await page.locator('.sell-preview img').getAttribute('src'),
      await page.locator('.photo-tile img').first().getAttribute('src'));
    await page.locator('[name=priceMode]').selectOption('FIXED');
    assert.equal(await page.locator('.sell-preview .mode.FIXED').innerText(), '一口价');
    await contrast(page, colorScheme + ' with photos');
    await page.locator('[name=priceMode]').selectOption('FREE');
    assert.equal(await page.locator('.sell-preview .card__price').innerText(), '免费');
    assert.equal(await page.locator('.sell-preview .mode').count(), 0);
    assert.ok(await page.locator('[value=publish]').isDisabled());
    const names = await page.evaluate(() => window.motion);
    for (const name of ['page-in', 'filters', 'photo-in', 'viewer-in']) {
      if (!names.includes(name)) failures.push([colorScheme, 'Missing animation', name]);
    }
    await page.emulateMedia({reducedMotion: 'reduce'});
    await page.evaluate(() => { window.motion = []; });
    await page.locator('.brand').click();
    await page.locator('.toggle').click();
    await page.locator('.card').first().click();
    await page.locator('.detail').waitFor();
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    const reduced = await page.evaluate(() => window.motion);
    if (reduced.length) failures.push([colorScheme, 'Unexpected reduced motion', reduced]);
    await checkProfile(page, colorScheme);
    await page.close();
  }
  assert.deepEqual(failures, []);
  console.log('PASS storefront contrast, profile, navigation, filters, gallery and reduced motion in dark and light modes');
} finally {
  await browser.close();
}
