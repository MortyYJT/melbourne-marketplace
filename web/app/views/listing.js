// Listing detail + make an offer. The listing status shown to everyone is a projection and can lag the
// trade for a few seconds, so this view re-reads the listing, the visitor's offer and its trade on a timer.
import {h, clear} from '../dom.js';
import {request, friendly} from '../api.js';
import {session} from '../session.js';
import {categoryOf} from '../categories.js';
import {money, conditionLabel, timeAgo, toCents} from '../format.js';
import {photo} from '../art.js';
import {poller} from '../poll.js';
import {statusBadge} from '../components/listing-card.js';
import {skeletonGrid, errorState} from '../components/state.js';
import {toast} from '../components/toast.js';
import {openAuth} from '../components/auth-dialog.js';
import {isSample, cleanDescription} from '../samples.js';

// What a buyer sees for each offer / trade state. No identifiers, no internal status names.
const OFFER_TEXT = {
  OPEN: ['waiting', 'Offer sent', 'Waiting for the seller to reply. Your offer doesn’t reserve the item.'],
  REJECTED: ['closed', 'Offer declined', 'The seller declined this offer. You can make a new one.'],
  WITHDRAWN: ['closed', 'Offer withdrawn', 'You withdrew this offer.'],
  EXPIRED: ['closed', 'Offer expired', 'This offer is no longer open.']
};
const TRADE_TEXT = {
  RESERVED: ['The seller accepted. The item is reserved for you', 'Next step: pay. Payments here are simulated, so no money moves.'],
  PAID_SIMULATED: ['Payment received (simulated)', 'Next step: meet the seller and both confirm the handover.'],
  COMPLETED: ['Trade complete', 'The item is yours. Enjoy it.'],
  CANCELLED: ['Trade cancelled', 'This trade was cancelled and any simulated payment refunded.']
};

export function listingView(id) {
  const root = h('div', {class: 'container'}, skeletonGrid(1));
  let state = null, stopped = false, signature = '', polling = null;
  const live = h('span', {class: 'live', role: 'status'});
  const panel = h('aside', {class: 'panel', 'aria-label': 'Make an offer'});
  // Phones: a bar keeps "Make an offer" one tap away until the panel itself is on screen.
  const bar = h('div', {class: 'offer-bar', 'data-hidden': 'true'});
  let panelVisible = false, observer = null;
  const reduceMotion = () => matchMedia('(prefers-reduced-motion: reduce)').matches;

  async function fetchState() {
    const item = await request(`/api/v1/listings/${encodeURIComponent(id)}`);
    const next = {item, seller: state?.seller ?? null, offer: null, trade: null};
    const me = session.get();
    const jobs = [];
    if (!next.seller) jobs.push(request(`/api/v1/users/${item.sellerId}`).then(s => { next.seller = s; }, () => {}));
    if (me && me.id !== item.sellerId) jobs.push((async () => {
      const offers = await request(`/api/v1/offers/mine?role=BUYER&listingId=${item.id}&size=5`);
      next.offer = offers.items.find(o => o.status === 'OPEN' || o.status === 'ACCEPTED') || offers.items[0] || null;
      if (next.offer?.tradeId) next.trade = await request(`/api/v1/trades/${next.offer.tradeId}`);
    })());
    await Promise.all(jobs);
    return next;
  }

  async function refresh() {
    const next = await fetchState();
    if (stopped) return;
    const sig = JSON.stringify([next.item.status, next.item.contentVersion, next.offer?.status, next.offer?.version, next.trade?.status, next.trade?.version, session.get()?.id]);
    const first = !state;
    state = next;
    if (first) drawAll(); else if (sig !== signature) drawPanel();
    signature = sig;
  }

  function drawAll() {
    const {item, seller} = state;
    const sample = isSample(item);
    clear(root).append(
      h('nav', {class: 'crumbs', 'aria-label': 'Breadcrumb'}, h('a', {href: '#/'}, '← All listings')),
      h('div', {class: 'detail'},
        h('div', {class: 'detail__left'},
          photo(item, {size: 'hero', alt: `${categoryOf(item.category).label} item (photo coming soon)`}),
          h('section', {class: 'copy stack', 'aria-labelledby': 'about-item'},
            h('h2', {id: 'about-item', class: 'visually-hidden'}, 'About this item'),
            h('p', {class: 'prose'}, cleanDescription(item)),
            seller && h('p', {class: 'muted'}, `Sold by ${seller.displayName}`))),
        h('div', {class: 'detail__right'},
          h('div', {class: 'head'},
            h('div', {class: 'chips'}, sample && h('span', {class: 'badge badge--sample'}, 'Sample listing'), statusBadge(item.status)),
            h('h1', {class: 'detail__title'}, item.title),
            h('p', {class: 'detail__price'}, money(item.priceCents)),
            sample && h('p', {class: 'sample-note'}, 'A sample listing so you can try the marketplace. Not a real item.')),
          panel,
          h('dl', {class: 'facts'},
            h('div', null, h('dt', null, 'Suburb'), h('dd', null, item.suburb)),
            h('div', null, h('dt', null, 'Condition'), h('dd', null, conditionLabel(item.condition))),
            h('div', null, h('dt', null, 'Category'), h('dd', null, categoryOf(item.category).label)),
            h('div', null, h('dt', null, 'Listed'), h('dd', null, timeAgo(item.createdAt)))))),
      bar);
    watchPanel();
    drawPanel();
  }

  function drawPanel() { drawPanelBody(); syncBar(); }

  function drawPanelBody() {
    const {item, offer, trade} = state;
    const me = session.get();
    clear(panel);
    panel.append(h('div', {class: 'panel__status'}, h('h2', null, trade ? 'Your trade' : 'Make an offer'), live));
    if (me && me.id === item.sellerId) { panel.append(h('p', null, 'This is your listing.')); return; }
    if (trade) { const [title, text] = TRADE_TEXT[trade.status] || ['Trade in progress', '']; panel.append(h('div', {class: 'offer-state'}, h('strong', null, `${title} · ${money(trade.amountCents)}`), h('p', null, text))); return; }
    if (offer && offer.status !== 'ACCEPTED') {
      const [tone, title, text] = OFFER_TEXT[offer.status] || ['closed', 'Offer closed', ''];
      panel.append(h('div', {class: `offer-state offer-state--${tone}`}, h('strong', null, `${title} · ${money(offer.amountCents)}`), h('p', null, text)));
      if (offer.status === 'OPEN') panel.append(h('button', {class: 'btn btn--block', type: 'button', onclick: e => withdraw(e.currentTarget, offer)}, 'Withdraw offer'));
      if (offer.status !== 'OPEN' && item.status === 'AVAILABLE') panel.append(offerForm());
      return;
    }
    if (offer?.status === 'ACCEPTED') { panel.append(h('div', {class: 'offer-state'}, h('strong', null, 'Offer accepted'), h('p', null, 'Setting up your trade…'))); return; }
    if (item.status === 'SOLD') { panel.append(h('p', null, 'This item has been sold.'), h('a', {class: 'btn', href: '#/'}, 'Find something similar')); return; }
    if (item.status !== 'AVAILABLE') { panel.append(h('p', null, 'Someone is buying this right now. If the sale falls through it may open up again, so check back soon.')); return; }
    if (!me) {
      panel.append(h('p', null, `Asking ${money(item.priceCents)}. Sign in to send the seller an offer.`),
        h('button', {class: 'btn btn--primary btn--block', type: 'button', onclick: () => openAuth({reason: 'Sign in to make an offer'})}, 'Sign in to make an offer'));
      return;
    }
    panel.append(offerForm());
  }

  function syncBar() {
    const {item, offer, trade} = state;
    const me = session.get();
    const canOffer = item.status === 'AVAILABLE' && !trade && !(offer && offer.status === 'OPEN' || offer?.status === 'ACCEPTED') && !(me && me.id === item.sellerId);
    document.body.classList.toggle('has-offer-bar', canOffer);
    clear(bar).append(h('span', {class: 'offer-bar__price'}, h('strong', null, money(item.priceCents)), h('span', null, 'Asking price')),
      h('button', {class: 'btn btn--primary btn--large', type: 'button', onclick: () => {
        if (!session.get()) { openAuth({reason: 'Sign in to make an offer'}); return; }
        panel.scrollIntoView({behavior: reduceMotion() ? 'auto' : 'smooth', block: 'center'});
        panel.querySelector('input')?.focus({preventScroll: true});
      }}, 'Make an offer'));
    bar.dataset.hidden = String(!canOffer || panelVisible);
  }

  function watchPanel() {
    observer?.disconnect();
    observer = new IntersectionObserver(([entry]) => { panelVisible = entry.isIntersecting; bar.dataset.hidden = String(panelVisible || !document.body.classList.contains('has-offer-bar')); },
      {rootMargin: '0px 0px -72px 0px', threshold: 0.25}); // hide the bar only when a good part of the panel is visible
    observer.observe(panel);
  }

  function offerForm() {
    const {item} = state;
    const error = h('p', {class: 'form-error', role: 'alert', hidden: true});
    const form = h('form', {class: 'stack', onsubmit: async event => {
      event.preventDefault();
      const button = form.querySelector('button'); error.hidden = true;
      let amountCents;
      try { amountCents = toCents(new FormData(form).get('amount')); if (amountCents < 100) throw new Error('Offers start at $1.'); }
      catch (e) { error.textContent = e.message; error.hidden = false; return; }
      button.setAttribute('aria-busy', 'true'); button.disabled = true;
      try {
        await request(`/api/v1/listings/${encodeURIComponent(item.id)}/offers`, 'POST', {amountCents});
        toast('Offer sent. The seller will be in touch.');
        await polling.now();
      } catch (e) {
        error.textContent = friendly(e); error.hidden = false;
        if (e.code === 'LISTING_LOCKED' || e.code === 'LISTING_SOLD') polling.now();
      } finally { button.removeAttribute('aria-busy'); button.disabled = false; }
    }},
      h('label', {class: 'field'}, 'Your offer', h('div', {class: 'input-money'}, h('input', {class: 'input', name: 'amount', inputMode: 'decimal', required: true, autocomplete: 'off', value: (item.priceCents / 100).toFixed(item.priceCents % 100 ? 2 : 0)})),
        h('span', {class: 'field__hint'}, `Asking ${money(item.priceCents)}`)),
      error, h('button', {class: 'btn btn--primary btn--block', type: 'submit'}, 'Send offer'),
      h('p', {class: 'muted'}, 'An offer doesn’t reserve the item. Nothing is charged: payments are simulated.'));
    return form;
  }

  async function withdraw(button, offer) {
    button.setAttribute('aria-busy', 'true'); button.disabled = true;
    try { await request(`/api/v1/offers/${offer.id}/withdraw`, 'POST', {}); toast('Offer withdrawn.'); await polling.now(); }
    catch (e) { toast(friendly(e)); button.removeAttribute('aria-busy'); button.disabled = false; }
  }

  function drawLive({paused, failed, at}) {
    live.className = `live${paused || failed ? ' live--paused' : ''}`;
    clear(live).append(h('span', {class: 'live__dot', 'aria-hidden': 'true'}),
      paused ? 'Paused while this tab is hidden' : failed ? 'Can’t refresh right now. Retrying…' : `Updated ${new Date(at).toLocaleTimeString('en-AU', {hour: 'numeric', minute: '2-digit', second: '2-digit'})}`);
  }

  async function start() {
    try { await refresh(); }
    catch (error) {
      clear(root).append(error.status === 404 ? errorState({title: 'This listing isn’t available', text: 'It may have been removed or sold. Browse for something similar.', onRetry: null})
        : errorState({title: 'We couldn’t load this listing', text: friendly(error), onRetry: () => { clear(root).append(skeletonGrid(1)); start(); }}));
      if (error.status === 404) root.querySelector('.state').append(h('a', {class: 'btn', href: '#/'}, 'Back to listings'));
      return;
    }
    polling = poller(refresh, {intervalMs: 6000, onState: drawLive});
    drawLive({paused: false, failed: false, at: Date.now()});
  }
  // A sign-in / sign-out changes what the panel offers (the access token is not part of this view).
  const unsubscribe = session.subscribe(() => { if (state) { state.offer = null; state.trade = null; drawPanel(); polling?.now(); } });
  start();
  return {node: root, destroy() { stopped = true; polling?.stop(); unsubscribe(); observer?.disconnect(); document.body.classList.remove('has-offer-bar'); }};
}
