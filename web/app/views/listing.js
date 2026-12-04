// Listing detail + make an offer. The listing status shown to everyone is a projection and can lag the
// trade for a few seconds, so this view re-reads the listing, the visitor's offer and its trade on a timer,
// and never shows a status that contradicts the trade (see effectiveStatus).
import {h, clear} from '../dom.js';
import {request, friendly} from '../api.js';
import {session} from '../session.js';
import {categoryLabel} from '../categories.js';
import {money, conditionLabel, timeAgo, toCents, clock} from '../format.js';
import {t} from '../i18n/index.js';
import {photo} from '../art.js';
import {poller} from '../poll.js';
import {statusBadge} from '../components/listing-card.js';
import {skeletonGrid, errorState} from '../components/state.js';
import {toast} from '../components/toast.js';
import {openAuth} from '../components/auth-dialog.js';
import {publishListing, unpublishListing, isEditable} from '../components/listing-actions.js';
import {isSample, cleanDescription} from '../samples.js';

const OFFER_TONE = {OPEN: 'waiting', REJECTED: 'closed', WITHDRAWN: 'closed', EXPIRED: 'closed'};

/** The listing's public status is a projection that can lag; the viewer's own trade is newer news. */
export function effectiveStatus(item, trade) {
  if (trade?.status === 'COMPLETED') return 'SOLD';
  if (trade && ['RESERVED', 'PAID_SIMULATED'].includes(trade.status) && item.status !== 'SOLD') return 'RESERVED';
  return item.status;
}

export function listingView(id, {setTitle = () => {}} = {}) {
  const root = h('div', {class: 'container'}, skeletonGrid(1));
  let state = null, stopped = false, signature = '', polling = null;
  const live = h('span', {class: 'live'});                       // visible "updated at": never announced
  const alert = h('span', {class: 'visually-hidden', role: 'status'});   // announces only a pause or a failure
  const panel = h('aside', {class: 'panel', 'aria-label': t('panel.aria')});
  const badgeSlot = h('span', {class: 'badge-slot'});
  // Phones: a bar keeps "Make an offer" one tap away until the panel itself is on screen.
  const bar = h('div', {class: 'offer-bar', 'data-hidden': 'true', inert: true});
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
    let next;
    try { next = await fetchState(); }
    catch (error) {
      if (error.status === 404 && state && !stopped) { polling?.stop(); showUnavailable(); return; }   // removed while the page was open
      throw error;
    }
    if (stopped) return;
    const sig = JSON.stringify([next.item.status, next.item.contentVersion, next.offer?.status, next.offer?.version, next.trade?.status, next.trade?.version, session.get()?.id]);
    const first = !state;
    state = next;
    if (first) { drawAll(); setTitle(`${next.item.title} · ${t('brand')}`); } else if (sig !== signature) drawPanel();
    signature = sig;
  }

  const status = () => effectiveStatus(state.item, state.trade);

  function drawAll() {
    const {item, seller} = state;
    const sample = isSample(item);
    clear(root).append(
      h('nav', {class: 'crumbs', 'aria-label': t('detail.crumbs')}, h('a', {href: '#/'}, t('detail.back'))),
      h('div', {class: 'detail'},
        h('div', {class: 'detail__left'},
          photo(item, {size: 'hero', alt: t('detail.photoAlt', {category: categoryLabel(item.category)})}),
          h('section', {class: 'copy stack', 'aria-labelledby': 'about-item'},
            h('h2', {id: 'about-item', class: 'visually-hidden'}, t('detail.about')),
            h('p', {class: 'prose'}, cleanDescription(item)),
            seller && h('p', {class: 'muted'}, t('detail.seller', {name: seller.displayName})))),
        h('div', {class: 'detail__right'},
          h('div', {class: 'head'},
            h('div', {class: 'chips'}, sample && h('span', {class: 'badge badge--sample'}, t('badge.sampleListing')), badgeSlot),
            h('h1', {class: 'detail__title'}, item.title),
            h('p', {class: 'detail__price'}, money(item.priceCents)),
            sample && h('p', {class: 'sample-note'}, t('detail.sampleNote'))),
          panel,
          h('dl', {class: 'facts'},
            h('div', null, h('dt', null, t('facts.suburb')), h('dd', null, item.suburb)),
            h('div', null, h('dt', null, t('facts.condition')), h('dd', null, conditionLabel(item.condition))),
            h('div', null, h('dt', null, t('facts.category')), h('dd', null, categoryLabel(item.category))),
            h('div', null, h('dt', null, t('facts.listed')), h('dd', null, timeAgo(item.createdAt)))))),
      bar);
    watchPanel();
    drawPanel();
  }

  function drawPanel() { clear(badgeSlot).append(statusBadge(status())); drawPanelBody(); syncBar(); }

  function drawPanelBody() {
    const {item, offer, trade} = state;
    const me = session.get();
    const now = status();
    clear(panel);
    panel.append(h('div', {class: 'panel__status'}, h('h2', null, trade ? t('panel.tradeTitle') : t('panel.offerTitle')), live, alert));
    if (me && me.id === item.sellerId) {
      panel.append(h('p', null, t('panel.own')), ownerActions(item), h('a', {href: '#/deals?role=SELLER'}, t('panel.viewOffers')));
      return;
    }
    if (trade) {
      panel.append(h('div', {class: 'offer-state'}, h('strong', null, `${t(`trade.${trade.status}.title`)} · ${money(trade.amountCents)}`), h('p', null, t(`trade.${trade.status}.text`))),
        h('a', {class: 'btn btn--block', href: '#/deals'}, trade.status === 'RESERVED' ? t('panel.goPay') : trade.status === 'PAID_SIMULATED' ? t('panel.goConfirm') : t('panel.viewTrade')));
      return;
    }
    if (offer && offer.status !== 'ACCEPTED') {
      panel.append(h('div', {class: `offer-state offer-state--${OFFER_TONE[offer.status] || 'closed'}`}, h('strong', null, `${t(`offer.${offer.status}.title`)} · ${money(offer.amountCents)}`), h('p', null, t(`offer.${offer.status}.text`))));
      if (offer.status === 'OPEN') panel.append(h('button', {class: 'btn btn--block', type: 'button', onclick: e => withdraw(e.currentTarget, offer)}, t('panel.withdraw')));
      if (offer.status !== 'OPEN' && now === 'AVAILABLE') panel.append(offerForm());
      return;
    }
    if (offer?.status === 'ACCEPTED') { panel.append(h('div', {class: 'offer-state'}, h('strong', null, t('offer.ACCEPTED.title')), h('p', null, t('offer.ACCEPTED.text')))); return; }
    if (now === 'SOLD') { panel.append(h('p', null, t('panel.sold')), h('a', {class: 'btn', href: '#/'}, t('panel.findSimilar'))); return; }
    if (now !== 'AVAILABLE') { panel.append(h('p', null, t('panel.busy'))); return; }
    if (!me) {
      panel.append(h('p', null, t('panel.signedOut', {price: money(item.priceCents)})),
        h('button', {class: 'btn btn--primary btn--block', type: 'button', onclick: () => openAuth({reason: t('auth.reasonOffer')})}, t('panel.signInToOffer')));
      return;
    }
    panel.append(offerForm());
  }

  function ownerActions(item) {
    const act = (label, work, doneKey, primary) => h('button', {class: `btn btn--block${primary ? ' btn--primary' : ''}`, type: 'button', onclick: async e => {
      const button = e.currentTarget; button.setAttribute('aria-busy', 'true'); button.disabled = true;
      try { await work(item); toast(t(doneKey)); await polling.now(); } catch (error) { toast(friendly(error)); button.removeAttribute('aria-busy'); button.disabled = false; }
    }}, label);
    return h('div', {class: 'stack'},
      isEditable(item) && h('a', {class: 'btn btn--block', href: `#/sell/${encodeURIComponent(item.id)}`}, t('panel.manage')),
      isEditable(item) && act(t('mine.publish'), publishListing, 'toast.published', true),
      item.status === 'AVAILABLE' && act(t('mine.unpublish'), unpublishListing, 'toast.unpublished'));
  }

  function syncBar() {
    const {item, offer, trade} = state;
    const me = session.get();
    const busy = trade || offer?.status === 'OPEN' || offer?.status === 'ACCEPTED';
    const canOffer = status() === 'AVAILABLE' && !busy && !(me && me.id === item.sellerId);
    document.body.classList.toggle('has-offer-bar', canOffer);
    clear(bar).append(h('span', {class: 'offer-bar__price'}, h('strong', null, money(item.priceCents)), h('span', null, t('panel.askingPrice'))),
      h('button', {class: 'btn btn--primary btn--large', type: 'button', onclick: () => {
        if (!session.get()) { openAuth({reason: t('auth.reasonOffer')}); return; }
        panel.scrollIntoView({behavior: reduceMotion() ? 'auto' : 'smooth', block: 'center'});
        panel.querySelector('input')?.focus({preventScroll: true});
      }}, t('panel.offerNow')));
    setBarHidden(!canOffer || panelVisible);
  }

  /** A hidden bar also leaves the tab order and the accessibility tree. */
  function setBarHidden(hidden) { bar.dataset.hidden = String(hidden); bar.inert = hidden; }

  function watchPanel() {
    observer?.disconnect();
    observer = new IntersectionObserver(([entry]) => { panelVisible = entry.isIntersecting; setBarHidden(panelVisible || !document.body.classList.contains('has-offer-bar')); },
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
      try { amountCents = toCents(new FormData(form).get('amount')); if (amountCents < 100) throw new Error(t('err.amountMin')); }
      catch (e) { error.textContent = e.message; error.hidden = false; return; }
      button.setAttribute('aria-busy', 'true'); button.disabled = true;
      try {
        await request(`/api/v1/listings/${encodeURIComponent(item.id)}/offers`, 'POST', {amountCents});
        toast(t('toast.offerSent'));
        await polling.now();
      } catch (e) {
        error.textContent = friendly(e); error.hidden = false;
        if (e.code === 'LISTING_LOCKED' || e.code === 'LISTING_SOLD') polling.now();
      } finally { button.removeAttribute('aria-busy'); button.disabled = false; }
    }},
      h('label', {class: 'field'}, t('panel.yourOffer'), h('div', {class: 'input-money'}, h('input', {class: 'input', name: 'amount', inputMode: 'decimal', required: true, autocomplete: 'off', value: (item.priceCents / 100).toFixed(item.priceCents % 100 ? 2 : 0)})),
        h('span', {class: 'field__hint'}, t('panel.asking', {price: money(item.priceCents)}))),
      error, h('button', {class: 'btn btn--primary btn--block', type: 'submit'}, t('panel.send')),
      h('p', {class: 'muted'}, t('panel.note')));
    return form;
  }

  async function withdraw(button, offer) {
    button.setAttribute('aria-busy', 'true'); button.disabled = true;
    try { await request(`/api/v1/offers/${offer.id}/withdraw`, 'POST', {}); toast(t('toast.offerWithdrawn')); await polling.now(); }
    catch (e) { toast(friendly(e)); button.removeAttribute('aria-busy'); button.disabled = false; }
  }

  function drawLive({paused, failed, at}) {
    live.className = `live${paused || failed ? ' live--paused' : ''}`;
    clear(live).append(h('span', {class: 'live__dot', 'aria-hidden': 'true'}), paused ? t('panel.paused') : failed ? t('panel.failed') : t('panel.updated', {time: clock(at)}));
    alert.textContent = paused ? t('panel.paused') : failed ? t('panel.failed') : '';
  }

  function showUnavailable() {
    document.body.classList.remove('has-offer-bar');
    clear(root).append(errorState({title: t('detail.notFoundTitle'), text: t('detail.notFoundText'), onRetry: null}));
    root.querySelector('.state').append(h('a', {class: 'btn', href: '#/'}, t('detail.backToList')));
  }

  async function start() {
    try { await refresh(); }
    catch (error) {
      if (stopped) return;
      if (error.status === 404) { showUnavailable(); return; }
      clear(root).append(errorState({title: t('detail.errorTitle'), text: friendly(error), onRetry: () => { clear(root).append(skeletonGrid(1)); start(); }}));
      return;
    }
    if (stopped || !state) return;     // the view was closed (or the listing vanished) while the first load was in flight
    polling = poller(refresh, {intervalMs: 6000, onState: drawLive});
    drawLive({paused: false, failed: false, at: Date.now()});
  }
  // A sign-in / sign-out changes what the panel offers (the access token is not part of this view).
  // Only a real sign-in, sign-out or expiry changes what the panel offers; a silent token rotation changes nothing.
  const unsubscribe = session.subscribe((_, reason) => {
    if (!state || reason === 'refreshed') return;
    state.offer = null; state.trade = null; signature = '';   // private data goes at once; the next fetch redraws
    drawPanel();
    polling?.now().then(() => { if (reason === 'signed-in') panel.querySelector('input[name=amount]')?.focus({preventScroll: true}); });
  });
  start();
  return {node: root, destroy() { stopped = true; polling?.stop(); unsubscribe(); observer?.disconnect(); document.body.classList.remove('has-offer-bar'); }};
}
