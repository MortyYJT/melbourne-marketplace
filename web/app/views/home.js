// Home / browse. Filters live in the URL so a search can be shared and the back button works.
import {h, clear} from '../dom.js';
import {request, friendly} from '../api.js';
import {CATEGORIES, SUBURBS} from '../categories.js';
import {conditions} from '../format.js';
import {t} from '../i18n/index.js';
import {glyph} from '../art.js';
import {replaceQuery, pageNumber} from '../router.js';
import {listingCard} from '../components/listing-card.js';
import {skeletonGrid, emptyState, errorState} from '../components/state.js';
import {isSample} from '../samples.js';

const PAGE_SIZE = 12;
const SORTS = ['NEWEST', 'PRICE_ASC', 'PRICE_DESC'];

function option(value, label, selected) { return h('option', {value, selected: selected === value}, label); }

export function homeView(params) {
  const root = h('div');
  const results = h('div');
  let serial = 0;

  const set = (key, value) => { value ? params.set(key, value) : params.delete(key); params.delete('page'); };
  const apply = () => { replaceQuery(params); load(); };

  function dollarsToCents(text) {
    const n = Number(String(text).replace(/[A$,\s]/g, ''));
    return text !== '' && Number.isFinite(n) && n >= 0 ? Math.round(n * 100) : null;
  }

  const filters = h('form', {class: 'filters', id: 'filters', 'aria-label': t('home.filtersLabel'), onsubmit: e => e.preventDefault()},
    h('select', {class: 'select', 'aria-label': t('home.suburb'), onchange: e => { set('suburb', e.target.value); apply(); }},
      option('', t('home.suburbAll'), params.get('suburb') || ''), SUBURBS.map(s => option(s, s, params.get('suburb') || ''))),
    h('select', {class: 'select', 'aria-label': t('home.condition'), onchange: e => { set('condition', e.target.value); apply(); }},
      option('', t('home.conditionAny'), params.get('condition') || ''), conditions().map(([k, l]) => option(k, l, params.get('condition') || ''))),
    h('div', {class: 'input-money'}, h('input', {class: 'input', inputMode: 'decimal', placeholder: t('home.maxPrice'), 'aria-label': t('home.maxPriceLabel'),
      value: params.has('maxPriceCents') ? Number(params.get('maxPriceCents')) / 100 : '',
      onchange: e => { set('maxPriceCents', dollarsToCents(e.target.value)); apply(); }})),
    h('select', {class: 'select', 'aria-label': t('home.sort'), onchange: e => { set('sort', e.target.value === 'NEWEST' ? '' : e.target.value); apply(); }},
      SORTS.map(k => option(k, t(`sort.${k}`), params.get('sort') || 'NEWEST'))));

  // Chips are built once and only aria-pressed changes, so keyboard focus stays where it is.
  const chipFor = (key, label, icon) => h('button', {class: 'chip', type: 'button', 'data-category': key, 'aria-pressed': 'false',
    onclick: () => { set('category', key && (params.get('category') === key ? '' : key)); paintChips(); apply(); }}, icon, label);
  const chips = h('div', {class: 'chips', role: 'group', 'aria-label': t('home.category')},
    chipFor('', t('home.all')), ...CATEGORIES.map(c => chipFor(c.key, t(`cat.${c.key}`), glyph(c.key, 18))));
  function paintChips() {
    const active = params.get('category') || '';
    for (const chip of chips.children) chip.setAttribute('aria-pressed', String(chip.dataset.category === active));
  }
  paintChips();

  const toggle = h('button', {class: 'btn filters__toggle', type: 'button', 'aria-expanded': 'false', 'aria-controls': 'filters',
    onclick: e => { const open = filters.classList.toggle('is-open'); e.currentTarget.setAttribute('aria-expanded', String(open)); }}, t('home.filters'));
  const count = h('span', {class: 'muted', role: 'status'});

  root.append(
    h('section', {class: 'container hero'}, h('h1', null, t('home.h1')), h('p', {class: 'lead'}, t('home.lead'))),
    h('div', {class: 'container'}, h('div', {class: 'toolbar'}, chips, filters),
      h('div', {class: 'results-head'}, count, toggle), results));

  async function load() {
    const mine = ++serial;
    const page = pageNumber(params);
    const query = new URLSearchParams({size: PAGE_SIZE, page, status: 'AVAILABLE'});
    for (const key of ['category', 'suburb', 'condition', 'sort', 'minPriceCents', 'maxPriceCents']) if (params.get(key)) query.set(key, params.get(key));
    clear(results).append(skeletonGrid(8)); count.textContent = t('home.loading');
    try {
      const data = await request(`/api/v1/listings?${query}`);
      if (mine !== serial) return;
      clear(results);
      count.textContent = t('home.count', {n: data.totalElements});
      const items = data.items;
      if (!items.length) {
        results.append(emptyState({title: t('home.emptyTitle'), text: t('home.emptyText'), action: h('a', {class: 'btn', href: '#/'}, t('home.clear'))}));
        return;
      }
      if (items.some(isSample)) results.append(h('p', {class: 'sample-note'}, h('span', {class: 'badge badge--sample'}, t('badge.sample')), t('home.sampleNote')));
      results.append(h('div', {class: 'grid'}, items.map(listingCard)));
      const last = (data.page + 1) * data.size >= data.totalElements;
      if (data.page > 0 || !last) results.append(h('nav', {class: 'pager', 'aria-label': t('pager.label')},
        h('button', {class: 'btn', type: 'button', disabled: data.page === 0, onclick: () => go(page - 1)}, t('pager.prev')),
        h('span', {class: 'muted'}, t('pager.page', {page: data.page + 1, pages: Math.max(1, Math.ceil(data.totalElements / data.size))})),
        h('button', {class: 'btn', type: 'button', disabled: last, onclick: () => go(page + 1)}, t('pager.next'))));
    } catch (error) {
      if (mine !== serial) return;
      count.textContent = '';
      clear(results).append(errorState({title: t('home.errorTitle'), text: friendly(error), onRetry: load}));
    }
  }
  const go = page => { page ? params.set('page', page) : params.delete('page'); replaceQuery(params); load(); scrollTo({top: 0, behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth'}); };

  load();
  return {node: root, destroy() { serial++; }};
}
