// Home / browse. Filters live in the URL so a search can be shared and the back button works.
import {h, clear} from '../dom.js';
import {request, friendly} from '../api.js';
import {CATEGORIES, SUBURBS} from '../categories.js';
import {CONDITIONS} from '../format.js';
import {glyph} from '../art.js';
import {homeHref, replaceQuery, navigate} from '../router.js';
import {listingCard} from '../components/listing-card.js';
import {skeletonGrid, emptyState, errorState} from '../components/state.js';
import {isSample} from '../samples.js';

const PAGE_SIZE = 12;
const SORTS = [['NEWEST', 'Newest first'], ['PRICE_ASC', 'Price: low to high'], ['PRICE_DESC', 'Price: high to low']];

function option(value, label, selected) { return h('option', {value, selected: selected === value}, label); }

export function homeView(params) {
  const root = h('div');
  const results = h('div', {'aria-live': 'polite'});
  let serial = 0;

  const set = (key, value) => { value ? params.set(key, value) : params.delete(key); params.delete('page'); };
  const apply = () => { replaceQuery(params); load(); };

  function dollarsToCents(text) {
    const n = Number(String(text).replace(/[$,\s]/g, ''));
    return text !== '' && Number.isFinite(n) && n >= 0 ? Math.round(n * 100) : null;
  }

  const filters = h('form', {class: 'filters', id: 'filters', 'aria-label': 'Filters', onsubmit: e => e.preventDefault()},
    h('select', {class: 'select', 'aria-label': 'Suburb', onchange: e => { set('suburb', e.target.value); apply(); }},
      option('', 'All suburbs', params.get('suburb') || ''), SUBURBS.map(s => option(s, s, params.get('suburb') || ''))),
    h('select', {class: 'select', 'aria-label': 'Condition', onchange: e => { set('condition', e.target.value); apply(); }},
      option('', 'Any condition', params.get('condition') || ''), CONDITIONS.map(([k, l]) => option(k, l, params.get('condition') || ''))),
    h('div', {class: 'input-money'}, h('input', {class: 'input', inputMode: 'decimal', placeholder: 'Highest price', 'aria-label': 'Highest price in dollars',
      value: params.has('maxPriceCents') ? Number(params.get('maxPriceCents')) / 100 : '',
      onchange: e => { const c = dollarsToCents(e.target.value); set('maxPriceCents', c); apply(); }})),
    h('select', {class: 'select', 'aria-label': 'Sort by', onchange: e => { set('sort', e.target.value === 'NEWEST' ? '' : e.target.value); apply(); }},
      SORTS.map(([k, l]) => option(k, l, params.get('sort') || 'NEWEST'))));

  const chips = h('div', {class: 'chips', role: 'group', 'aria-label': 'Category'});
  function drawChips() {
    const active = params.get('category') || '';
    clear(chips).append(h('button', {class: 'chip', type: 'button', 'aria-pressed': String(!active), onclick: () => { set('category', ''); drawChips(); apply(); }}, 'Everything'),
      ...CATEGORIES.map(c => h('button', {class: 'chip', type: 'button', 'aria-pressed': String(active === c.key), onclick: () => { set('category', active === c.key ? '' : c.key); drawChips(); apply(); }}, glyph(c.key, 18), c.label)));
  }
  drawChips();

  const toggle = h('button', {class: 'btn filters__toggle', type: 'button', 'aria-expanded': 'false', 'aria-controls': 'filters',
    onclick: e => { const open = filters.classList.toggle('is-open'); e.currentTarget.setAttribute('aria-expanded', String(open)); }}, 'Filters');

  const count = h('span', {class: 'muted', role: 'status'});
  root.append(
    h('section', {class: 'container hero'}, h('h1', null, 'Good things, second time around.'),
      h('p', {class: 'lead'}, 'Furniture, books, bikes and more from people around Melbourne. Make an offer and meet to hand it over.')),
    h('div', {class: 'container'}, h('div', {class: 'toolbar'}, chips, filters),
      h('div', {class: 'results-head'}, count, toggle), results));

  async function load() {
    const mine = ++serial;
    const page = Number(params.get('page') || 0);
    const query = new URLSearchParams({size: PAGE_SIZE, page, status: 'AVAILABLE'});
    for (const key of ['category', 'suburb', 'condition', 'sort', 'minPriceCents', 'maxPriceCents']) if (params.get(key)) query.set(key, params.get(key));
    clear(results).append(skeletonGrid(8)); count.textContent = 'Loading…';
    try {
      const data = await request(`/api/v1/listings?${query}`);
      if (mine !== serial) return;
      const items = data.items;
      clear(results);
      count.textContent = data.totalElements === 1 ? '1 listing' : `${data.totalElements} listings`;
      if (!items.length) {
        results.append(emptyState({title: 'Nothing here yet', text: 'Try a different suburb or category, or clear the filters.',
          action: h('a', {class: 'btn', href: '#/'}, 'Clear filters')}));
        return;
      }
      if (items.some(isSample)) results.append(h('p', {class: 'sample-note'}, h('span', {class: 'badge badge--sample'}, 'Sample'), 'Items marked Sample are placeholders so you can try the marketplace. They aren’t real goods.'));
      results.append(h('div', {class: 'grid'}, items.map(listingCard)));
      const last = (data.page + 1) * data.size >= data.totalElements;
      if (data.page > 0 || !last) results.append(h('nav', {class: 'pager', 'aria-label': 'Pages'},
        h('button', {class: 'btn', type: 'button', disabled: data.page === 0, onclick: () => go(page - 1)}, 'Previous'),
        h('span', {class: 'muted'}, `Page ${data.page + 1} of ${Math.max(1, Math.ceil(data.totalElements / data.size))}`),
        h('button', {class: 'btn', type: 'button', disabled: last, onclick: () => go(page + 1)}, 'Next')));
    } catch (error) {
      if (mine !== serial) return;
      count.textContent = ''; clear(results).append(errorState({title: 'We couldn’t load listings', text: friendly(error), onRetry: load}));
    }
  }
  const go = page => { page ? params.set('page', page) : params.delete('page'); replaceQuery(params); load(); scrollTo({top: 0, behavior: 'smooth'}); };

  load();
  return {node: root, destroy() { serial++; }};
}
