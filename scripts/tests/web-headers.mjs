import assert from 'node:assert/strict';
import http from 'node:http';
import https from 'node:https';
const base = process.argv[2] || 'http://localhost:8088';
const policy = "default-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";
function headers(path) {
  const url = new URL(path, base);
  return new Promise((resolve, reject) => {
    (url.protocol === 'https:' ? https : http).get(url, response => {
      response.resume();
      resolve({raw:response.rawHeaders,status:response.statusCode});
    }).on('error',reject);
  });
}
for(const path of ['/', '/app/main.js', '/app/client.js', '/app/theme-init.js', '/icons/favicon.svg', '/icons/manifest.json', '/icons/apple-touch-icon.png', '/app/i18n/zh-CN.js', '/app/app.css', '/app/views/listing.js', '/styles.css', '/tokens.css', '/base.css', '/api/v1/health', '/api/v1/users/me', '/api/missing.js', '/.hidden.js']) {
  const {raw,status} = await headers(path);
  const values = name => raw.filter((value,index) => index % 2 === 1 && raw[index-1].toLowerCase() === name.toLowerCase());
  assert.deepEqual(values('Content-Security-Policy'),[policy],path);
  assert.deepEqual(values('X-Content-Type-Options'),['nosniff'],path);
  assert.deepEqual(values('Referrer-Policy'),['strict-origin-when-cross-origin'],path);
  if(path.startsWith('/api/')) assert.deepEqual(values('Cache-Control'),['no-store'],path);
  else if(path !== '/.hidden.js') assert.deepEqual(values('Cache-Control'),['no-cache'],path);
  else assert(!values('Cache-Control').includes('no-cache'),path);
  if(!path.startsWith('/api/')) assert.equal(status,path === '/.hidden.js' ? 403 : 200,path);
}
// The removed project page is not served and nothing falls back to index.html for it.
for(const path of ['/about.html', '/about.js', '/status.js']) assert.equal((await headers(path)).status, 404, path);
// Photos (ADR-013): their own locked-down policy, and a 404 must never be cached as immutable.
const photoPolicy = "default-src 'none'; sandbox";
for(const path of ['/photos/p/01950000-0000-7000-8000-00000000ffff.jpg', '/photos/static/missing.jpg']) {
  const {raw,status} = await headers(path);
  const values = name => raw.filter((value,index) => index % 2 === 1 && raw[index-1].toLowerCase() === name.toLowerCase());
  assert.equal(status,404,path);
  assert.deepEqual(values('Content-Security-Policy'),[photoPolicy],path);
  assert.deepEqual(values('X-Content-Type-Options'),['nosniff'],path);
  assert.deepEqual(values('Referrer-Policy'),['strict-origin-when-cross-origin'],path);
  assert.deepEqual(values('Cache-Control'),[],path);
}
{ // The shipped placeholder is a real file: immutable cache, the same locked-down policy.
  const {raw,status} = await headers('/photos/static/no-photo.jpg');
  const values = name => raw.filter((value,index) => index % 2 === 1 && raw[index-1].toLowerCase() === name.toLowerCase());
  assert.equal(status,200);
  assert.deepEqual(values('Content-Type'),['image/jpeg']);
  assert.deepEqual(values('Content-Security-Policy'),[photoPolicy]);
  assert.deepEqual(values('X-Content-Type-Options'),['nosniff']);
  assert.deepEqual(values('Cache-Control'),['public, max-age=31536000, immutable']);
}
// A directory is never listed, and it carries the same headers.
for(const path of ['/photos/p/', '/photos/static/']) {
  const {raw,status} = await headers(path);
  const values = name => raw.filter((value,index) => index % 2 === 1 && raw[index-1].toLowerCase() === name.toLowerCase());
  assert([403,404].includes(status),`${path} ${status}`);
  assert.deepEqual(values('Content-Security-Policy'),[photoPolicy],path);
  assert.deepEqual(values('X-Content-Type-Options'),['nosniff'],path);
  assert.deepEqual(values('Cache-Control'),[],path);
}
console.log('PASS CSP, unique security headers, revalidated HTML/JS/CSS, API no-store, removed pages 404, photo file and directory headers');
