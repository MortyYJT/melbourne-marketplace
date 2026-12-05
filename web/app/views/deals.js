// My offers and trades, as buyer or as seller, with every action the contract allows:
// buyer: withdraw an offer, mark a trade as paid; seller: accept or decline an offer; both: confirm handover, cancel.
// Rows refresh on a timer too (poll.js), so the other side's actions show up without a reload.
import {h, clear, fill} from '../dom.js';
import {request, friendly} from '../api.js';
import {session} from '../session.js';
import {money, dateTime} from '../format.js';
import {t} from '../i18n/index.js';
import {listingHref} from '../router.js';
import {poller} from '../poll.js';
import {skeletonGrid, errorState, emptyState} from '../components/state.js';
import {toast} from '../components/toast.js';
import {confirmDialog} from '../components/confirm.js';
import {lockActions} from '../components/busy.js';
import {openAuth} from '../components/auth-dialog.js';

const enc = encodeURIComponent;
const titles = new Map();   // listing id -> promise of the title; null only when the listing is really gone (404)
const titleOf = id => {
  if (!titles.has(id)) {
    titles.set(id, request(`/api/v1/listings/${enc(id)}`).then(l => l.title, error => {
      if (error.status !== 404) titles.delete(id);   // a hiccup must not hide the title for the rest of the tab's life
      return null;
    }));
  }
  return titles.get(id);
};
session.subscribe((_, reason) => { if (reason !== 'refreshed') titles.clear(); });   // another user may see other titles

export function dealsView(params) {
  const role = params.get('role') === 'SELLER' ? 'SELLER' : 'BUYER';
  const root = h('div', {class: 'container'});
  const body = h('div', {class: 'stack'});
  let serial = 0, stopped = false, polling = null, signature = '';

  function run(label, work, doneKey) {
    return h('button', {class: 'btn', type: 'button', onclick: async e => {
      const unlock = lockActions(e.currentTarget);   // every button of the card, so two actions cannot overlap
      try { await work(); toast(t(doneKey)); await polling.now(); }
      catch (error) { toast(friendly(error)); unlock(); polling.now(); }
    }}, label);
  }
  const post = (path) => () => request(path, 'POST', {});

  function listingLink(listingId, title) {
    return h('a', {class: 'row-card__title', href: listingHref(listingId)}, title ?? t('deals.itemGone'));
  }

  function offerCard(offer, title) {
    const actions = offer.status !== 'OPEN' ? [] : role === 'BUYER'
      ? [run(t('deals.withdraw'), post(`/api/v1/offers/${enc(offer.id)}/withdraw`), 'toast.offerWithdrawn')]
      : [run(t('deals.accept'), post(`/api/v1/offers/${enc(offer.id)}/accept`), 'toast.accepted'), run(t('deals.reject'), post(`/api/v1/offers/${enc(offer.id)}/reject`), 'toast.rejected')];
    return h('li', {class: 'deal'}, listingLink(offer.listingId, title),
      h('div', {class: 'deal__meta'}, h('strong', null, t('deals.offerAmount', {amount: money(offer.amountCents)})), h('span', {class: 'badge'}, t(`offerStatus.${offer.status}`))),
      actions.length > 0 && h('div', {class: 'actions'}, actions));
  }

  function tradeCard(trade, title) {
    const mineDone = role === 'BUYER' ? trade.buyerConfirmedAt : trade.sellerConfirmedAt;
    const actions = [];
    if (trade.status === 'RESERVED' && role === 'BUYER') actions.push(run(t('deals.pay'), post(`/api/v1/trades/${enc(trade.id)}/payment-simulation`), 'toast.paid'));
    if (trade.status === 'PAID_SIMULATED' && !mineDone) actions.push(run(t('deals.confirm'), post(`/api/v1/trades/${enc(trade.id)}/confirm-handover`), 'toast.confirmed'));
    if (['RESERVED', 'PAID_SIMULATED'].includes(trade.status)) actions.push(h('button', {class: 'btn', type: 'button', onclick: async e => {
      const button = e.currentTarget;   // read before awaiting: the event is gone afterwards
      if (!await confirmDialog({title: t('confirm.cancelTitle'), text: t('confirm.cancelText'), yes: t('confirm.cancelYes')})) return;
      const unlock = lockActions(button);
      try { await request(`/api/v1/trades/${enc(trade.id)}/cancel`, 'POST', {}); toast(t('toast.cancelled')); await polling.now(); }
      catch (error) { toast(friendly(error)); unlock(); }
    }}, t('deals.cancel')));
    return h('li', {class: 'deal'}, listingLink(trade.listingId, title),
      h('div', {class: 'deal__meta'}, h('strong', null, t('deals.tradeAmount', {amount: money(trade.amountCents)})), h('span', {class: 'badge'}, t(`tradeStatus.${trade.status}`))),
      trade.status === 'RESERVED' && trade.paymentDueAt && h('p', {class: 'muted'}, t('deals.payBy', {time: dateTime(trade.paymentDueAt)})),
      ['PAID_SIMULATED', 'COMPLETED'].includes(trade.status) && h('p', {class: 'muted'},
        trade.buyerConfirmedAt ? t('deals.buyerConfirmed') : t('deals.buyerPending'), ' · ', trade.sellerConfirmedAt ? t('deals.sellerConfirmed') : t('deals.sellerPending')),
      actions.length > 0 && h('div', {class: 'actions'}, actions));
  }

  async function load() {
    const mine = ++serial;
    const [offers, trades] = await Promise.all([request(`/api/v1/offers/mine?role=${role}&size=20`), request(`/api/v1/trades/mine?role=${role}&size=20`)]);
    if (mine !== serial || stopped) return;
    const sig = JSON.stringify([offers.items.map(o => [o.id, o.status, o.version]), trades.items.map(x => [x.id, x.status, x.version, x.buyerConfirmedAt, x.sellerConfirmedAt]), session.get()?.id]);
    if (sig === signature) return;
    const ids = [...new Set([...offers.items, ...trades.items].map(x => x.listingId))];
    const names = await Promise.all(ids.map(titleOf));
    if (mine !== serial || stopped) return;
    const title = id => names[ids.indexOf(id)];
    signature = sig;
    fill(body, 
      h('section', {'aria-labelledby': 'deals-trades'}, h('h2', {id: 'deals-trades', class: 'section-title'}, t('deals.trades')),
        trades.items.length ? h('ul', {class: 'rows'}, trades.items.map(x => tradeCard(x, title(x.listingId)))) : h('p', {class: 'muted'}, t('deals.noTrades'))),
      h('section', {'aria-labelledby': 'deals-offers'}, h('h2', {id: 'deals-offers', class: 'section-title'}, t('deals.offers')),
        offers.items.length ? h('ul', {class: 'rows'}, offers.items.map(x => offerCard(x, title(x.listingId)))) : h('p', {class: 'muted'}, t('deals.noOffers'))),
      h('p', {class: 'muted'}, t('deals.note')));
  }

  function draw() {
    clear(root);
    if (!session.get()) {
      root.append(emptyState({title: t('deals.signIn'), text: '', action: h('button', {class: 'btn btn--primary', type: 'button', onclick: () => openAuth()}, t('nav.signIn'))}));
      return;
    }
    const tab = (code, key) => h('a', {class: 'seg__btn tab-link', href: `#/deals?role=${code}`, 'aria-current': role === code ? 'page' : null}, t(key));
    root.append(h('h1', {class: 'page-title'}, t('deals.title')),
      h('nav', {class: 'seg seg--wide', 'aria-label': t('deals.role')}, tab('BUYER', 'deals.buyer'), tab('SELLER', 'deals.seller')),
      body);
    fill(body, skeletonGrid(2));
    signature = '';
    polling?.stop();
    polling = poller(load, {intervalMs: 6000});
    load().catch(e => fill(body, errorState({title: t('deals.errorTitle'), text: friendly(e), onRetry: draw})));
  }

  const unsubscribe = session.subscribe((_, reason) => { if (reason !== 'refreshed') draw(); });
  draw();
  return {node: root, destroy() { stopped = true; serial++; polling?.stop(); unsubscribe(); }};
}
