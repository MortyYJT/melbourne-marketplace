import {createClient, cents} from './demo-api.js';

const main = document.querySelector('#content');
const notice = document.querySelector('#notice');
let session = JSON.parse(sessionStorage.getItem('marketplace-session') || 'null');
const api = createClient({token: () => session?.accessToken});
const money = value => new Intl.NumberFormat('en-AU', {style:'currency', currency:'AUD'}).format(value / 100);
const escape = value => String(value ?? '').replace(/[&<>"']/g, char => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[char]));
let view = 0;

function message(text, error = false) { notice.textContent = text; notice.hidden = false; notice.classList.toggle('error', error); }
function accountLabel() { document.querySelector('#account-link').textContent = session ? session.name : 'Sign in / Register'; }
function saveSession(value) { session = value; sessionStorage.setItem('marketplace-session', JSON.stringify(value)); accountLabel(); }
function link(id) { return `<a href="#listing/${encodeURIComponent(id)}">View listing</a>`; }
function button(label, action, id, extra = '') { return `<button type="button" data-action="${action}" data-id="${escape(id)}" ${extra}>${label}</button>`; }
function select(name, label, options, selected = '') { return `<label>${label}<select name="${name}" aria-label="${label}">${options.map(([value,text]) => `<option value="${value}" ${selected === value ? 'selected' : ''}>${text}</option>`).join('')}</select></label>`; }
const conditions = ['NEW','LIKE_NEW','GOOD','FAIR','POOR'].map(x => [x,x.replaceAll('_',' ')]);
function field(name, label, value = '', attrs = '') { return `<label>${label}<input name="${name}" value="${escape(value)}" ${attrs}></label>`; }
function pager(data) {
  return `<div class="pager"><span>${data.totalElements} results · Page ${data.page + 1}</span><div class="actions">${data.page ? button('Previous','page',data.page - 1) : ''}${(data.page + 1) * data.size < data.totalElements ? button('Next','page',data.page + 1) : ''}</div></div>`;
}
function loginRequired() { main.innerHTML = '<h2>Sign in to continue</h2><p class="lead">Your listings, offers and trades are private.</p><p><a class="button primary" href="#account">Sign in / Register</a></p>'; }

async function render() {
  const current = ++view;
  const [route = 'browse', id] = location.hash.slice(1).split('/');
  const section = route.split('?')[0] || 'browse';
  const params = new URLSearchParams(route.split('?')[1] || '');
  notice.hidden = true;
  document.querySelectorAll('.tabs a').forEach(a => { a.removeAttribute('aria-current'); if(a.hash === `#${section}`) a.setAttribute('aria-current','page'); });
  main.innerHTML = '<p role="status">Loading…</p>';
  if (['mine','offers','trades','edit','create'].includes(section) && !session) { loginRequired(); return; }
  // Do not let a slower response replace a newer navigation.
  const show = html => { if(current === view) main.innerHTML = html; };
  try {
    if (section === 'account') {
      if (session) { show(`<h2>Hello, ${escape(session.name)}</h2><p class="lead">${escape(session.email)}</p><p>Access is stored only in this tab's session storage.</p><div class="actions">${button('Sign out','logout','')}</div>`); return; }
      show(`<h2>Your marketplace account</h2><div class="grid"><section class="panel"><h3>Sign in</h3><form data-form="login">${field('email','Email','','type="email" autocomplete="username" required')}${field('password','Password','','type="password" autocomplete="current-password" required')}<button class="primary">Sign in</button></form></section><section class="panel"><h3>New here?</h3><form data-form="register">${field('displayName','Display name','','maxlength="80" required')}${field('email','Email','','type="email" autocomplete="username" required')}${field('password','Password (8–72 characters)','','type="password" minlength="8" maxlength="72" autocomplete="new-password" required')}<button class="primary">Create account</button></form></section></div>`); return;
    }
    if (section === 'browse' || section === 'mine') {
      const mine = section === 'mine';
      const query = new URLSearchParams(params); query.set('size','12');
      const data = await api.request(`/api/v1/listings${mine ? '/mine' : ''}?${query}`);
      const filters = mine ? '' : `<form class="filters" data-form="search">${field('category','Category key',params.get('category') || '', 'placeholder="e.g. furniture" pattern="[a-z][a-z0-9-]*"')}${field('suburb','Suburb',params.get('suburb') || '', 'placeholder="e.g. Carlton" maxlength="100"')}${select('condition','Condition',[['','Any condition'],...conditions],params.get('condition') || '')}${field('minAUD','Min price (AUD)',params.has('minPriceCents') ? params.get('minPriceCents')/100 : '', 'type="number" min="0" step="0.01"')}${field('maxAUD','Max price (AUD)',params.has('maxPriceCents') ? params.get('maxPriceCents')/100 : '', 'type="number" min="0" step="0.01"')}${select('sort','Sort',[['NEWEST','Newest first'],['PRICE_ASC','Price: low to high'],['PRICE_DESC','Price: high to low']],params.get('sort') || 'NEWEST')}${select('status','Status',['AVAILABLE','RESERVED','SOLD'].map(x=>[x,x]),params.get('status') || 'AVAILABLE')}<button class="primary">Search listings</button><a href="#browse">Reset</a></form>`;
      show(`<div class="split"><h2>${mine ? 'My listings' : 'Around Melbourne'}</h2>${mine ? '<a class="button primary" href="#create">Create listing</a>' : '<span class="caption">Search by category, suburb, condition or price</span>'}</div>${filters}<div class="grid">${data.items.map(item => `<article class="card"><span class="badge">${item.status}</span><h3>${escape(item.title)}</h3><strong class="price">${money(item.priceCents)}</strong><p>${escape(item.suburb)} · ${escape(item.condition.replaceAll('_',' '))}</p><div class="actions">${link(item.id)}${mine ? ownerActions(item) : ''}</div></article>`).join('') || '<p>No listings yet. Try another filter or create your first listing.</p>'}</div>${pager(data)}`); return;
    }
    if (section === 'listing') {
      const item = await api.request(`/api/v1/listings/${encodeURIComponent(id)}`);
      const owner = session?.id === item.sellerId;
      show(`<div class="split"><h2>${escape(item.title)}</h2><span class="badge">${item.status}</span></div><div class="grid"><section class="panel"><strong class="price">${money(item.priceCents)}</strong><p>${escape(item.suburb)} · ${escape(item.category)} · ${escape(item.condition)}</p><p class="detail">${escape(item.description)}</p><p class="caption">Image references: ${escape(item.imageRefs.join(', '))}</p><div class="actions">${owner ? ownerActions(item) : ''}</div></section><section class="panel"><h3>Make an offer</h3>${owner ? '<p>This is your listing.</p>' : !session ? '<p><a href="#account">Sign in to offer</a></p>' : item.status !== 'AVAILABLE' ? '<p>This listing is not currently available.</p>' : `<form data-form="offer" data-id="${escape(item.id)}">${field('amount','Offer (AUD)',(item.priceCents/100).toFixed(2),'type="number" min="0" step="0.01" required')}<button class="primary">Send offer</button></form>`}<p class="caption">An offer does not reserve the item. The seller must accept it. Status updates may take a moment.</p>${button('Refresh status','refresh','')}</section></div>`); return;
    }
    if (section === 'create' || section === 'edit') {
      const item = section === 'edit' ? await api.request(`/api/v1/listings/${encodeURIComponent(id)}`) : {};
      show(`<h2>${section === 'edit' ? 'Edit listing' : 'List something good'}</h2><p class="muted">Edit drafts or unpublish before changing an available listing. Photos use opaque reference names; uploads are not part of this demo.</p><form class="editor" data-form="listing" data-id="${escape(item.id || '')}" data-version="${item.contentVersion || ''}">${field('title','Title',item.title || '','maxlength="120" required')}<label>Description<textarea name="description" maxlength="5000" required>${escape(item.description || '')}</textarea></label>${field('category','Category key',item.category || 'furniture','pattern="[a-z][a-z0-9-]*" maxlength="40" required')}${select('condition','Condition',conditions,item.condition || 'GOOD')}${field('price','Price (AUD)',item.priceCents == null ? '' : (item.priceCents/100).toFixed(2),'type="number" min="0" step="0.01" required')}${field('suburb','Suburb',item.suburb || 'Carlton','maxlength="100" required')}${field('imageRefs','Image references (comma separated)',(item.imageRefs || ['demo/item.jpg']).join(', '),'required')}<div class="actions"><button class="primary">Save listing</button><a href="#mine">Cancel</a></div></form>`); return;
    }
    if (section === 'offers' || section === 'trades') {
      const role = params.get('role') || 'BUYER';
      const query = new URLSearchParams(params); query.set('role',role); query.set('size','12');
      const data = await api.request(`/api/v1/${section}/mine?${query}`);
      show(`<div class="split"><h2>My ${section}</h2><div class="actions"><a class="button" href="#${section}?role=BUYER">As buyer</a><a class="button" href="#${section}?role=SELLER">As seller</a>${button('Refresh','refresh','')}</div></div><p class="caption">Showing ${escape(role.toLowerCase())} history. Payments and refunds are simulated.</p><div class="grid">${data.items.map(item => `<article class="card"><span class="badge">${item.status}</span><h3>${section === 'offers' ? 'Offer' : 'Trade'} · ${money(item.amountCents)}</h3>${link(item.listingId)}<code>${escape(item.id)}</code>${section === 'trades' ? `<p>Buyer handover: ${item.buyerConfirmedAt ? 'confirmed' : 'not confirmed'}<br>Seller handover: ${item.sellerConfirmedAt ? 'confirmed' : 'not confirmed'}</p>${item.cancellationReason ? `<p>${escape(item.cancellationReason)}</p>` : ''}` : ''}<div class="actions">${section === 'offers' ? offerActions(item,role) : tradeActions(item,role)}</div></article>`).join('') || `<p>No ${section} yet for this role.</p>`}</div>${pager(data)}`); return;
    }
    show('<h2>Page not found</h2><a href="#browse">Browse listings</a>');
  } catch(error) { if(current === view) { main.innerHTML = '<h2>Could not load this page</h2><p>Please retry, or sign in if your session expired.</p><button data-action="refresh">Retry</button>'; message(error.message, true); } }
}

function ownerActions(item) {
  const version = `data-version="${item.contentVersion}"`;
  if (['DRAFT','OFFLINE'].includes(item.status)) return `<a class="button" href="#edit/${item.id}">Edit</a>${button('Publish','publish',item.id,version)}`;
  if (item.status === 'AVAILABLE') return button('Unpublish','unpublish',item.id,version);
  return '';
}
function offerActions(item, role) {
  if (item.status !== 'OPEN') return '';
  return role === 'BUYER' ? button('Withdraw','withdraw',item.id) : button('Accept','accept',item.id) + button('Reject','reject',item.id);
}
function tradeActions(item, role) {
  if (!['RESERVED','PAID_SIMULATED'].includes(item.status)) return '';
  let html = item.status === 'RESERVED' && role === 'BUYER' ? button('Simulate payment','payment-simulation',item.id) : '';
  if (item.status === 'PAID_SIMULATED' && !(role === 'BUYER' ? item.buyerConfirmedAt : item.sellerConfirmedAt)) html += button('Confirm handover','confirm-handover',item.id);
  return html + button('Cancel trade','cancel',item.id);
}
async function busy(control, work) {
  control.disabled = true;
  try { await work(); }
  catch(error) { message(error.message + (error.status === 401 ? ' · Please sign in again.' : ''), true); }
  finally { control.disabled = false; }
}
function go(hash) { if(location.hash === hash) return render(); location.hash = hash; }
main.addEventListener('submit', event => {
  event.preventDefault();
  const form = event.target;
  busy(form.querySelector('button'), async () => {
    const values = Object.fromEntries(new FormData(form));
    const id = encodeURIComponent(form.dataset.id || '');
    switch(form.dataset.form) {
      case 'search': {
        const params = new URLSearchParams();
        for(const [key,value] of Object.entries(values)) if(value) params.set(key === 'minAUD' ? 'minPriceCents' : key === 'maxAUD' ? 'maxPriceCents' : key, key.endsWith('AUD') ? cents(value) : value);
        return go('#browse?' + params);
      }
      case 'register':
        await api.request('/api/v1/auth/register','POST',values);
        // Successful registration continues with the public login contract.
        delete values.displayName;
        break;
      case 'listing': {
        const body = {title:values.title,description:values.description,category:values.category,condition:values.condition,priceCents:cents(values.price),suburb:values.suburb,imageRefs:values.imageRefs.split(',').map(x=>x.trim()).filter(Boolean)};
        if(id) body.expectedContentVersion = Number(form.dataset.version);
        const item = await api.request('/api/v1/listings' + (id ? '/' + id : ''),id ? 'PATCH' : 'POST',body);
        return go('#listing/' + item.id);
      }
      case 'offer':
        await api.request(`/api/v1/listings/${id}/offers`,'POST',{amountCents:cents(values.amount)});
        return go('#offers?role=BUYER');
    }
    if (['login','register'].includes(form.dataset.form)) {
      const tokens = await api.request('/api/v1/auth/login','POST',values);
      const profile = await createClient({token:()=>tokens.accessToken}).request('/api/v1/users/me');
      saveSession({...tokens,id:profile.id,name:profile.displayName,email:profile.email});
      form.reset();
      go('#browse');
    }
  });
});
main.addEventListener('click', event => {
  const control = event.target.closest('button[data-action]');
  if(!control) return;
  busy(control, async () => {
    const {action,id,version} = control.dataset;
    if(action === 'refresh') return render();
    if(action === 'page') {
      const [section,query=''] = location.hash.split('?');
      const params = new URLSearchParams(query); params.set('page',id);
      return go((section || '#browse') + '?' + params);
    }
    if(action === 'logout') {
      try { await api.request('/api/v1/auth/logout','POST',{refreshToken:session.refreshToken}); }
      finally { saveSession(null); go('#account'); }
      return;
    }
    const scope = ['publish','unpublish'].includes(action) ? 'listings' : ['accept','reject','withdraw'].includes(action) ? 'offers' : 'trades';
    await api.request(`/api/v1/${scope}/${encodeURIComponent(id)}/${action}`,'POST',version ? {expectedContentVersion:Number(version)} : {});
    await render();
    message('Done. Refresh listing status if the projection has not caught up yet.');
  });
});
document.querySelector('.skip').addEventListener('click', event => { event.preventDefault(); main.focus(); });
document.querySelector('.tabs').addEventListener('click', event => {
  const anchor = event.target.closest('a');
  if(anchor?.hash === location.hash) { event.preventDefault(); render(); }
});
accountLabel();
window.addEventListener('hashchange', render);
render();
