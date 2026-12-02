// Optional developer check: PLAYWRIGHT_MODULE can point to an existing Playwright install.
import assert from 'node:assert/strict';
import {mkdir} from 'node:fs/promises';
const {chromium} = await import(process.env.PLAYWRIGHT_MODULE || 'playwright');
const browser = await chromium.launch({headless:true, ...(process.env.PLAYWRIGHT_EXECUTABLE ? {executablePath:process.env.PLAYWRIGHT_EXECUTABLE} : {})});
const base = process.argv[2] || 'http://localhost:8088';
const errors = [];
const seller = await browser.newPage({viewport:{width:1280,height:900}});
const buyer = await browser.newPage({viewport:{width:390,height:844}});
for (const page of [seller,buyer]) {
  page.on('pageerror', error => errors.push(error.message));
  page.on('console', entry => { if(entry.text().startsWith('CSP violation:')) errors.push(entry.text()); });
  await page.addInitScript(() => document.addEventListener('securitypolicyviolation', event => console.error('CSP violation: '+event.violatedDirective)));
}
const suffix = crypto.randomUUID().slice(0,8);
const password = crypto.randomUUID();
async function register(page,role) {
  await page.goto(base+'/demo.html#account');
  const form = page.locator('[data-form="register"]');
  await form.getByLabel('Display name').fill(`Browser ${role}`);
  await form.getByLabel('Email').fill(`browser-${role}-${suffix}@example.test`);
  await form.getByLabel('Password').fill(password);
  await form.getByRole('button',{name:'Create account'}).click();
  await page.waitForURL('**/demo.html#browse');
  await page.getByRole('heading',{name:'Around Melbourne'}).waitFor();
}
async function status(page,text) { await page.locator('.badge').filter({hasText:new RegExp('^'+text+'$')}).first().waitFor(); }
try {
  await seller.goto(base+'/');
  await seller.locator('h1').waitFor();
  assert.match(await seller.locator('h1').textContent(), /One item/);
  await seller.evaluate(() => document.fonts.ready);
  assert.equal(await seller.evaluate(async () => (await document.fonts.load('400 16px "Host Grotesk"')).length),1);
  await seller.goto(base+'/demo.html');
  await seller.getByRole('heading',{name:'Around Melbourne'}).waitFor();
  await register(seller,'seller');
  await seller.getByRole('link',{name:'My listings',exact:true}).click();
  await seller.getByRole('link',{name:'Create listing',exact:true}).click();
  await seller.getByLabel('Title',{exact:true}).fill('Browser desk <b>safe</b> '+suffix);
  await seller.getByLabel('Description',{exact:true}).fill('A local browser-verified demo listing.');
  await seller.getByLabel('Price (AUD)',{exact:true}).fill('100.05');
  await seller.getByRole('button',{name:'Save listing'}).click();
  await seller.waitForURL('**/demo.html#listing/*');
  const listingHash = new URL(seller.url()).hash;
  assert.equal(await seller.locator('h2 b').count(),0, 'user titles must be text, never HTML');
  await seller.getByRole('link',{name:'Edit',exact:true}).click();
  await seller.getByLabel('Title',{exact:true}).fill('Browser desk '+suffix);
  await seller.getByRole('button',{name:'Save listing'}).click();
  await seller.waitForURL('**/demo.html#listing/*');
  await seller.getByRole('button',{name:'Publish',exact:true}).click();await status(seller,'AVAILABLE');
  await seller.getByRole('button',{name:'Unpublish',exact:true}).click();await status(seller,'OFFLINE');
  await seller.getByRole('button',{name:'Publish',exact:true}).click();await status(seller,'AVAILABLE');
  await register(buyer,'buyer');
  await buyer.goto(base+'/demo.html'+listingHash);
  await buyer.getByLabel('Offer (AUD)').fill('90.00');
  await buyer.getByRole('button',{name:'Send offer'}).click();await status(buyer,'OPEN');
  await buyer.getByRole('button',{name:'Withdraw',exact:true}).click();await status(buyer,'WITHDRAWN');
  await buyer.goto(base+'/demo.html'+listingHash);
  await buyer.getByRole('button',{name:'Send offer'}).click();await status(buyer,'OPEN');
  await seller.goto(base+'/demo.html#offers?role=SELLER');
  await seller.getByRole('button',{name:'Reject',exact:true}).click();await status(seller,'REJECTED');
  await buyer.goto(base+'/demo.html'+listingHash);
  await buyer.getByRole('button',{name:'Send offer'}).click();await status(buyer,'OPEN');
  await seller.goto(base+'/demo.html#offers?role=SELLER');
  await seller.getByRole('button',{name:'Refresh',exact:true}).click();
  await seller.getByRole('button',{name:'Accept',exact:true}).click();await status(seller,'ACCEPTED');
  await buyer.goto(base+'/demo.html#trades?role=BUYER');
  await buyer.getByRole('button',{name:'Simulate payment',exact:true}).click();await status(buyer,'PAID_SIMULATED');
  await buyer.getByRole('button',{name:'Confirm handover',exact:true}).click();
  await buyer.getByText('Buyer handover: confirmed',{exact:false}).waitFor();
  await seller.goto(base+'/demo.html#trades?role=SELLER');
  await seller.getByRole('button',{name:'Confirm handover',exact:true}).click();await status(seller,'COMPLETED');
  await buyer.goto(base+'/demo.html'+listingHash);
  for(let attempt=0;attempt<20;attempt++) {
    if(await buyer.locator('.badge').textContent() === 'SOLD') break;
    await buyer.waitForTimeout(1000);await buyer.getByRole('button',{name:'Refresh status'}).click();
  }
  await status(buyer,'SOLD');
  await seller.goto(base+'/demo.html#create');
  await seller.getByLabel('Title',{exact:true}).fill('Cancel desk '+suffix);
  await seller.getByLabel('Description',{exact:true}).fill('Cancel path demo.');
  await seller.getByLabel('Price (AUD)',{exact:true}).fill('50.00');
  await seller.getByRole('button',{name:'Save listing'}).click();
  await seller.waitForURL('**/demo.html#listing/*');
  const cancelHash = new URL(seller.url()).hash;
  await seller.getByRole('button',{name:'Publish',exact:true}).click();await status(seller,'AVAILABLE');
  await buyer.goto(base+'/demo.html'+cancelHash);
  await buyer.getByRole('button',{name:'Send offer'}).click();await status(buyer,'OPEN');
  await seller.goto(base+'/demo.html#offers?role=SELLER');
  await seller.getByRole('button',{name:'Accept',exact:true}).click();
  await seller.getByRole('button',{name:'Accept',exact:true}).waitFor({state:'detached'});
  await buyer.goto(base+'/demo.html#trades?role=BUYER');
  await buyer.getByRole('button',{name:'Cancel trade',exact:true}).click();await status(buyer,'CANCELLED');
  await buyer.goto(base+'/demo.html#browse?suburb=Carlton&sort=PRICE_ASC');
  await buyer.getByRole('heading',{name:'Around Melbourne'}).waitFor();
  assert.equal(await buyer.getByLabel('Sort',{exact:true}).inputValue(),'PRICE_ASC');
  assert.equal(await buyer.getByLabel('Suburb',{exact:true}).inputValue(),'Carlton');
  assert.equal(await buyer.evaluate(() => document.documentElement.scrollWidth > innerWidth),false,'mobile overflow');
  await mkdir('scripts/target/screenshots',{recursive:true});
  await buyer.screenshot({path:'scripts/target/screenshots/demo-mobile.png',fullPage:true});
  await seller.goto(base+'/demo.html#browse');
  await seller.getByRole('heading',{name:'Around Melbourne'}).waitFor();
  await seller.screenshot({path:'scripts/target/screenshots/demo-desktop.png',fullPage:true});
  await seller.goto(base+'/demo.html#browse?page=1&suburb=Carlton');
  await seller.getByRole('button',{name:'Previous',exact:true}).click();
  await seller.waitForURL('**page=0**');
  assert.equal(await seller.getByLabel('Suburb',{exact:true}).inputValue(),'Carlton');
  assert.equal(await seller.evaluate(async () => (await document.fonts.load('500 16px "Host Grotesk"')).length),1);
  assert.deepEqual(errors,[]);
  console.log('PASS browser: register, default browse/filter/pagination, create/edit, publish/unpublish, withdraw/reject/accept, payment, both handovers, SOLD, cancel, XSS text, mobile layout, landing/fonts under CSP; no JS/CSP errors');
} catch(error) {
  console.error('Buyer page:', await buyer.locator('body').innerText());
  console.error('Seller page:', await seller.locator('body').innerText());
  throw error;
} finally {await browser.close();}
