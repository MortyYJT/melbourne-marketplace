// My listings: everything the seller owns, with the actions that make sense for each status.
import {h, clear} from '../dom.js';
import {request, friendly} from '../api.js';
import {session} from '../session.js';
import {money} from '../format.js';
import {t} from '../i18n/index.js';
import {listingHref} from '../router.js';
import {statusBadge} from '../components/listing-card.js';
import {photo} from '../art.js';
import {skeletonGrid, errorState, emptyState} from '../components/state.js';
import {toast} from '../components/toast.js';
import {openAuth} from '../components/auth-dialog.js';
import {publishListing, unpublishListing, isEditable} from '../components/listing-actions.js';
import {isSample} from '../samples.js';

export function mineView(params) {
  const root = h('div', {class: 'container'});
  let serial = 0, stopped = false;

  function row(item) {
    const act = (label, work, doneKey) => h('button', {class: 'btn', type: 'button', onclick: async e => {
      const button = e.currentTarget; button.setAttribute('aria-busy', 'true'); button.disabled = true;
      try { await work(item); toast(t(doneKey)); await load(); } catch (error) { toast(friendly(error)); button.removeAttribute('aria-busy'); button.disabled = false; }
    }}, label);
    return h('li', {class: 'row-card'},
      h('a', {class: 'row-card__photo', href: listingHref(item.id), tabIndex: -1, 'aria-hidden': 'true'}, photo(item)),
      h('div', {class: 'row-card__body'},
        h('div', {class: 'chips'}, statusBadge(item.status), isSample(item) && h('span', {class: 'badge badge--sample'}, t('badge.sample'))),
        h('a', {class: 'row-card__title', href: listingHref(item.id)}, item.title),
        h('span', {class: 'card__price'}, money(item.priceCents)),
        h('div', {class: 'actions'},
          h('a', {class: 'btn', href: listingHref(item.id)}, t('mine.view')),
          isEditable(item) && h('a', {class: 'btn', href: `#/sell/${encodeURIComponent(item.id)}`}, t('mine.edit')),
          isEditable(item) && act(t('mine.publish'), publishListing, 'toast.published'),
          item.status === 'AVAILABLE' && act(t('mine.unpublish'), unpublishListing, 'toast.unpublished'))));
  }

  async function load() {
    const mine = ++serial;
    if (!session.get()) {
      clear(root).append(emptyState({title: t('mine.signIn'), text: '', action: h('button', {class: 'btn btn--primary', type: 'button', onclick: () => openAuth()}, t('nav.signIn'))}));
      return;
    }
    const page = Number(params.get('page') || 0);
    try {
      const data = await request(`/api/v1/listings/mine?size=12&page=${page}`);
      if (mine !== serial || stopped) return;
      clear(root).append(
        h('div', {class: 'page-head'}, h('h1', {class: 'page-title'}, t('mine.title')), h('a', {class: 'btn btn--primary', href: '#/sell'}, t('nav.sell'))),
        data.items.length
          ? h('ul', {class: 'rows'}, data.items.map(row))
          : emptyState({title: t('mine.empty'), text: t('mine.emptyText'), action: h('a', {class: 'btn btn--primary', href: '#/sell'}, t('nav.sell'))}),
        (data.page > 0 || (data.page + 1) * data.size < data.totalElements) && h('nav', {class: 'pager', 'aria-label': t('pager.label')},
          h('button', {class: 'btn', type: 'button', disabled: data.page === 0, onclick: () => go(page - 1)}, t('pager.prev')),
          h('span', {class: 'muted'}, t('pager.page', {page: data.page + 1, pages: Math.max(1, Math.ceil(data.totalElements / data.size))})),
          h('button', {class: 'btn', type: 'button', disabled: (data.page + 1) * data.size >= data.totalElements, onclick: () => go(page + 1)}, t('pager.next'))));
    } catch (e) { if (mine === serial) clear(root).append(errorState({title: t('mine.errorTitle'), text: friendly(e), onRetry: load})); }
  }
  const go = page => { page ? params.set('page', page) : params.delete('page'); load(); };

  clear(root).append(skeletonGrid(4));
  const unsubscribe = session.subscribe((_, reason) => { if (reason !== 'refreshed') load(); });
  load();
  return {node: root, destroy() { stopped = true; serial++; unsubscribe(); }};
}
