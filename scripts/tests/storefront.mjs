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
    '/suburbs': [{id:'local', name:'Parkville', postcode:'3052'}], '/categories': [], '/notifications': {items: []}, '/favorites': {items: []}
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
  await page.locator('.profile .suburb-trigger').click();
  const region = page.getByRole('combobox', {name:'搜索地区'});
  await region.fill('墨大');
  await region.press('Enter');
  assert.equal(await page.inputValue('[name=defaultSuburbId]'), 'local');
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
  if (colorScheme === 'light') await page.emulateMedia({reducedMotion:'no-preference'});
  // Leave a slow response in flight while switching again. Late data must not replace the latest list.
  const notification = {type:'N01', notificationId:'offer-1', subjectId:crypto.randomUUID(), createdAt:new Date().toISOString()};
  let finishUnread;
  const pending = new Promise(resolve => { finishUnread = resolve; });
  await page.route('**/api/v1/notifications*', async route => {
    const query = new URL(route.request().url()).searchParams;
    if (query.has('limit')) return route.fulfill({json:{items:[]}});
    if (query.get('unread') === 'true') await pending;
    const readAt = query.get('unread') === 'false' ? notification.createdAt : null;
    await route.fulfill({json:{items:[{...notification, readAt}]}});
  });
  await page.locator('#nav a[href="#notifications"]').click();
  await page.locator('.notice').waitFor();
  await page.selectOption('[name=kind]', 'offer');
  await page.waitForURL(/kind=offer/);
  await page.locator('.notice').waitFor();
  const heading = await page.locator('#main h1').elementHandle();
  const unread = page.getByRole('link', {name:'未读', exact:true});
  await unread.click();
  await page.waitForURL(/unread=true/);
  assert.equal(await heading.evaluate(node => node.isConnected), true, 'keep the message heading mounted');
  assert.equal(new URLSearchParams(new URL(page.url()).hash.split('?')[1]).get('kind'), 'offer');
  await page.getByText('更新中…', {exact:true}).waitFor();
  assert.equal(await heading.evaluate(node => node.isConnected), true);
  const offset = await page.locator('.section-tabs').evaluate(strip => {
    const line = strip.querySelector('.tab-line').getBoundingClientRect();
    const active = strip.querySelector('[aria-current]').getBoundingClientRect();
    return Math.abs(line.left - active.left) + Math.abs(line.width - active.width);
  });
  assert.ok(offset < 2, 'the underline follows the selected label');
  await page.getByRole('link', {name:'已读', exact:true}).click();
  await page.locator('.notice:not(.unread)').waitFor();
  finishUnread();
  await page.waitForLoadState('networkidle');
  assert.equal(await page.locator('.notice.unread').count(), 0);
  assert.equal(await page.inputValue('[name=kind]'), 'offer');
  assert.equal(await page.locator('.section-tabs [aria-current=page]').innerText(), '已读');
  await contrast(page, colorScheme + ' notifications');
}

try {
  for (const colorScheme of ['dark', 'light']) {
    const page = await browser.newPage({colorScheme, viewport: {width: 1440, height: 968}});
    page.setDefaultTimeout(5000);
    page.on('pageerror', error => failures.push([colorScheme, error.message]));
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
    await page.waitForFunction(mode => getComputedStyle(document.documentElement).colorScheme === mode, opposite);
    assert.equal(await scheme(), opposite);
    await page.locator('#theme').click();
    await page.waitForFunction(mode => getComputedStyle(document.documentElement).colorScheme === mode, colorScheme);
    assert.equal(await scheme(), colorScheme);
    await page.evaluate(() => {
      for (let i = 0; i < 6; i++) document.querySelector('#theme').click();
    });
    await page.waitForFunction(mode => getComputedStyle(document.documentElement).colorScheme === mode, colorScheme);
    await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight));
    await page.fill('[name=q]', 'a');
    await page.click('.search button');
    await page.getByText('“a” 的搜索结果').waitFor();
    assert.equal(await page.evaluate(() => window.scrollY), 0);
    await page.locator('.reset').click();
    await page.getByText('全部商品', {exact:true}).waitFor();
    const area = page.locator('.suburb-trigger');
    const region = page.getByRole('combobox', {name:'搜索地区'});
    await area.click();
    assert.equal(await page.locator('.suburb-list [role=option]').count(), 8);
    await region.fill('3128');
    await contrast(page, colorScheme + ' region search');
    await page.locator('.suburb-list [role=option]').filter({hasText:'Box Hill South'}).click();
    await page.waitForURL(/suburb=/);
    assert.match(await area.innerText(), /Box Hill South/);
    await area.click();
    await region.fill('not-a-suburb');
    await region.press('Escape');
    assert.match(await area.innerText(), /Box Hill South/);
    await page.locator('.reset').click();
    await page.waitForURL(/#market$/);
    await page.locator(".reset").waitFor({state:"hidden"});
    assert.equal(await area.innerText(), '全部区域');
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
    await area.click();
    await region.fill('Carlton');
    await region.press('ArrowDown');
    await region.press('Enter');
    assert.match(await page.locator('.sell-preview').innerText(), /Carlton North 3054/);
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
