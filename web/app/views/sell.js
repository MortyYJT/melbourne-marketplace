// Create or edit a listing. Drafts and taken-down listings are editable; an available one must be taken down first.
// Photo upload is M6-02: until then the API's required image reference is a fixed placeholder (kept when editing).
import {h, clear} from '../dom.js';
import {request, friendly} from '../api.js';
import {session} from '../session.js';
import {CATEGORIES, SUBURBS} from '../categories.js';
import {conditions, toCents} from '../format.js';
import {t} from '../i18n/index.js';
import {listingHref} from '../router.js';
import {skeletonGrid, errorState, emptyState} from '../components/state.js';
import {toast} from '../components/toast.js';
import {openAuth} from '../components/auth-dialog.js';
import {publishListing, isEditable} from '../components/listing-actions.js';
import {cleanDescription, isSample, SAMPLE_MARK} from '../samples.js';

const PLACEHOLDER_REF = 'pending/no-photo.jpg';

export function sellView(id) {
  const root = h('div', {class: 'container narrow'});
  let stopped = false;

  function needSignIn() {
    clear(root).append(emptyState({title: t('auth.reasonSell'), text: '', action: h('button', {class: 'btn btn--primary', type: 'button', onclick: () => openAuth({reason: t('auth.reasonSell')})}, t('nav.signIn'))}));
  }

  function form(item) {
    const error = h('p', {class: 'form-error', role: 'alert', hidden: true});
    const suburbs = item?.suburb && !SUBURBS.includes(item.suburb) ? [item.suburb, ...SUBURBS] : SUBURBS;
    const field = (label, control, hint) => h('label', {class: 'field'}, label, control, hint && h('span', {class: 'field__hint'}, hint));
    const f = h('form', {class: 'stack', onsubmit: e => e.preventDefault()},
      field(t('sell.title'), h('input', {class: 'input', name: 'title', required: true, maxLength: 120, value: item?.title || '', autocomplete: 'off'}), t('sell.titleHint')),
      field(t('sell.description'), h('textarea', {class: 'input textarea', name: 'description', required: true, maxLength: 5000, rows: 6}, item ? cleanDescription(item) : ''), t('sell.descHint')),
      h('div', {class: 'row'},
        field(t('sell.category'), h('select', {class: 'select', name: 'category'}, CATEGORIES.map(c => h('option', {value: c.key, selected: (item?.category || 'furniture') === c.key}, t(`cat.${c.key}`))))),
        field(t('sell.condition'), h('select', {class: 'select', name: 'condition'}, conditions().map(([k, l]) => h('option', {value: k, selected: (item?.condition || 'GOOD') === k}, l))))),
      h('div', {class: 'row'},
        field(t('sell.price'), h('div', {class: 'input-money'}, h('input', {class: 'input', name: 'price', required: true, inputMode: 'decimal', autocomplete: 'off', value: item ? (item.priceCents / 100).toFixed(item.priceCents % 100 ? 2 : 0) : ''}))),
        field(t('sell.suburb'), h('select', {class: 'select', name: 'suburb'}, suburbs.map(s => h('option', {value: s, selected: (item?.suburb || 'Carlton') === s}, s))))),
      h('p', {class: 'muted'}, t('sell.photos')), h('p', {class: 'muted'}, t('sell.draftHint')), error,
      h('div', {class: 'actions'},
        h('button', {class: 'btn', type: 'button', 'data-intent': 'save'}, item ? t('sell.save') : t('sell.saveDraft')),
        h('button', {class: 'btn btn--primary', type: 'button', 'data-intent': 'publish'}, item ? t('sell.savePublish') : t('sell.publish')),
        h('a', {class: 'btn btn--quiet', href: item ? listingHref(item.id) : '#/mine'}, t('sell.cancel'))));

    f.addEventListener('click', async event => {
      const button = event.target.closest('button[data-intent]');
      if (!button) return;
      if (!f.reportValidity()) return;
      const values = Object.fromEntries(new FormData(f));
      error.hidden = true;
      let priceCents;
      try { priceCents = toCents(values.price); if (priceCents < 100) throw new Error(t('err.amountMin')); }
      catch (e) { error.textContent = e.message; error.hidden = false; return; }
      for (const b of f.querySelectorAll('button')) { b.disabled = true; }
      button.setAttribute('aria-busy', 'true');
      try {
        const body = {title: values.title.trim(), description: (item && isSample(item) ? SAMPLE_MARK : '') + values.description.trim(), category: values.category, condition: values.condition,
          priceCents, suburb: values.suburb, imageRefs: item?.imageRefs?.length ? item.imageRefs : [PLACEHOLDER_REF]};
        if (item) body.expectedContentVersion = item.contentVersion;
        let saved = await request(item ? `/api/v1/listings/${encodeURIComponent(item.id)}` : '/api/v1/listings', item ? 'PATCH' : 'POST', body);
        if (button.dataset.intent === 'publish') { await publishListing(saved); toast(t('toast.published')); }
        else toast(t('toast.saved'));
        location.hash = button.dataset.intent === 'publish' ? listingHref(saved.id) : '#/mine';
      } catch (e) {
        error.textContent = friendly(e); error.hidden = false;
        for (const b of f.querySelectorAll('button')) b.disabled = false;
        button.removeAttribute('aria-busy');
      }
    });
    return f;
  }

  async function start() {
    if (!session.get()) { needSignIn(); return; }
    if (!id) { clear(root).append(h('h1', {class: 'page-title'}, t('sell.new')), form(null)); return; }
    clear(root).append(skeletonGrid(1));
    try {
      const item = await request(`/api/v1/listings/${encodeURIComponent(id)}`);
      if (stopped) return;
      if (!isEditable(item)) {
        clear(root).append(emptyState({title: t('sell.lockedTitle'), text: t('sell.lockedText'), action: h('a', {class: 'btn', href: '#/mine'}, t('sell.toMine'))}));
        return;
      }
      clear(root).append(h('h1', {class: 'page-title'}, t('sell.edit')), form(item));
    } catch (e) { clear(root).append(errorState({title: t('state.errorTitle'), text: friendly(e), onRetry: start})); }
  }
  const unsubscribe = session.subscribe((_, reason) => { if (!stopped && reason !== 'refreshed') start(); });
  start();
  return {node: root, destroy() { stopped = true; unsubscribe(); }};
}
