import {h} from '../dom.js';
import {photo} from '../art.js';
import {categoryLabel} from '../categories.js';
import {t} from '../i18n/index.js';
import {money, statusLabel} from '../format.js';
import {listingHref} from '../router.js';
import {isSample} from '../samples.js';

export const statusBadge = status => h('span', {class: `badge badge--${status.toLowerCase()}`}, statusLabel(status));

export function listingCard(item, index = 0) {
  return h('a', {class: 'card', href: listingHref(item.id), vars: {'--i': Math.min(index, 12)}},
    photo(item),
    item.status !== 'AVAILABLE' && statusBadge(item.status),
    isSample(item) && h('span', {class: 'badge badge--sample'}, t('badge.sample')),
    h('div', {class: 'card__body'},
      h('span', {class: 'card__price'}, money(item.priceCents)),
      h('span', {class: 'card__title'}, item.title),
      h('span', {class: 'card__meta'}, `${item.suburb} · ${categoryLabel(item.category)}`)));
}
