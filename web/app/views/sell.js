// Create or edit a listing. Drafts and taken-down listings are editable; an available one must be taken down first.
// Photos are shrunk in the browser and uploaded one by one (ADR-013); a listing with none gets the placeholder reference,
// because the API requires at least one.
// The form survives a language switch (snapshot/restore) and a session that ends mid-edit (a banner, not a restart).
import {h, clear, fill} from '../dom.js';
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
import {photoPicker, uploadWithSession} from '../components/photo-picker.js';
import {createPhotoSet, compress, isUploadedRef, PLACEHOLDER_REF} from '../photos.js';

const enc = encodeURIComponent;

export function sellView(id, {restore = null} = {}) {
  const root = h('div', {class: 'container narrow'});
  let stopped = false, formNode = null, banner = null, loaded = null, owner = null;   // owner: who the form belongs to
  let photoSet = restore?.id === id ? restore.photos ?? null : null, picker = null;                                // the form's photos; a language switch hands them on

  const snapshot = () => (formNode ? {id, values: Object.fromEntries(new FormData(formNode)), item: loaded, photos: photoSet} : null);

  function needSignIn() {
    formNode = null;
    fill(root, emptyState({title: t('auth.reasonSell'), text: '', action: h('button', {class: 'btn btn--primary', type: 'button', onclick: () => openAuth({reason: t('auth.reasonSell')})}, t('nav.signIn'))}));
  }

  function form(initial, values) {
    owner = session.get()?.id ?? null;
    let item = initial;           // the saved listing: it changes after a first save, so a retry edits it instead of creating another
    const error = h('p', {class: 'form-error', role: 'alert', hidden: true});
    banner = h('p', {class: 'form-error form-banner', role: 'alert', hidden: true}, t('form.signedOut'), ' ',
      h('button', {class: 'btn', type: 'button', onclick: () => openAuth()}, t('nav.signIn')));
    photoSet ??= createPhotoSet({compress, upload: uploadWithSession, initial: (item?.imageRefs || []).filter(isUploadedRef)});
    picker?.destroy();
    picker = photoPicker(photoSet);
    const suburbs = item?.suburb && !SUBURBS.includes(item.suburb) ? [item.suburb, ...SUBURBS] : SUBURBS;
    const val = (name, fallback) => values?.[name] ?? fallback;
    const field = (label, control, hint) => h('label', {class: 'field'}, label, control, hint && h('span', {class: 'field__hint'}, hint));
    const save = h('button', {class: 'btn', type: 'submit'}, item ? t('sell.save') : t('sell.saveDraft'));
    const publish = h('button', {class: 'btn btn--primary', type: 'button'}, item ? t('sell.savePublish') : t('sell.publish'));
    const cancel = h('a', {class: 'btn btn--quiet', href: item ? listingHref(item.id) : '#/mine'}, t('sell.cancel'));
    const f = h('form', {class: 'stack'}, banner,
      field(t('sell.title'), h('input', {class: 'input', name: 'title', required: true, maxLength: 120, value: val('title', item?.title || ''), autocomplete: 'off'}), t('sell.titleHint')),
      field(t('sell.description'), h('textarea', {class: 'input textarea', name: 'description', required: true, maxLength: 5000, rows: 6}, val('description', item ? item.description : '')), t('sell.descHint')),
      h('div', {class: 'row'},
        field(t('sell.category'), h('select', {class: 'select', name: 'category'}, CATEGORIES.map(c => h('option', {value: c.key, selected: val('category', item?.category || 'furniture') === c.key}, t(`cat.${c.key}`))))),
        field(t('sell.condition'), h('select', {class: 'select', name: 'condition'}, conditions().map(([k, l]) => h('option', {value: k, selected: val('condition', item?.condition || 'GOOD') === k}, l))))),
      h('div', {class: 'row'},
        field(t('sell.price'), h('div', {class: 'input-money'}, h('input', {class: 'input', name: 'price', required: true, inputMode: 'decimal', autocomplete: 'off', value: val('price', item ? (item.priceCents / 100).toFixed(item.priceCents % 100 ? 2 : 0) : '')}))),
        field(t('sell.suburb'), h('select', {class: 'select', name: 'suburb'}, suburbs.map(s => h('option', {value: s, selected: val('suburb', item?.suburb || 'Carlton') === s}, s))))),
      picker.node, h('p', {class: 'muted'}, t('sell.draftHint')), error,
      h('div', {class: 'actions'}, save, publish, cancel));
    banner.hidden = Boolean(session.get());

    async function submit(intent) {
      if (!f.reportValidity()) return;
      const data = Object.fromEntries(new FormData(f));
      error.hidden = true;
      if (photoSet.busy() || photoSet.failed()) { error.textContent = t(photoSet.busy() ? 'photo.busy' : 'photo.failed'); error.hidden = false; return; }
      let priceCents;
      try { priceCents = toCents(data.price); if (priceCents < 100) throw new Error(t('err.amountMin')); }
      catch (e) { error.textContent = e.message; error.hidden = false; return; }
      const buttons = [...f.querySelectorAll('button')];
      for (const b of buttons) b.disabled = true;
      (intent === 'publish' ? publish : save).setAttribute('aria-busy', 'true');
      try {
        const body = {title: data.title.trim(), description: data.description.trim(), category: data.category, condition: data.condition,
          priceCents, suburb: data.suburb, imageRefs: photoSet.refs().length ? photoSet.refs() : [PLACEHOLDER_REF]};
        if (item) body.expectedContentVersion = item.contentVersion;
        item = loaded = await request(item ? `/api/v1/listings/${enc(item.id)}` : '/api/v1/listings', item ? 'PATCH' : 'POST', body);
        cancel.href = listingHref(item.id);          // from now on "cancel" leaves for the saved listing
        if (intent === 'publish') { await publishListing(item); toast(t('toast.published')); }
        else toast(t('toast.saved'));
        location.hash = intent === 'publish' ? listingHref(item.id) : '#/mine';
      } catch (e) {
        // A first save that worked is kept in `item`, so trying again edits it (right version) instead of duplicating it.
        error.textContent = friendly(e); error.hidden = false;
        for (const b of buttons) b.disabled = false;
        save.textContent = t('sell.save'); publish.textContent = t('sell.savePublish');
        (intent === 'publish' ? publish : save).removeAttribute('aria-busy');
      }
    }
    f.addEventListener('submit', event => { event.preventDefault(); submit('save'); });   // Enter saves the draft
    publish.addEventListener('click', () => submit('publish'));
    return f;
  }

  async function start() {
    if (!session.get()) { needSignIn(); return; }
    if (restore && restore.id === id && restore.values) {                    // same page, new language: keep what was typed
      const keep = restore; restore = null;
      loaded = keep.item; formNode = form(keep.item, keep.values);
      fill(root, h('h1', {class: 'page-title'}, t(id ? 'sell.edit' : 'sell.new')), formNode);
      return;
    }
    if (!id) { formNode = form(null); fill(root, h('h1', {class: 'page-title'}, t('sell.new')), formNode); return; }
    fill(root, skeletonGrid(1));
    try {
      const item = await request(`/api/v1/listings/${enc(id)}`);
      if (stopped) return;
      if (!isEditable(item)) {
        fill(root, emptyState({title: t('sell.lockedTitle'), text: t('sell.lockedText'), action: h('a', {class: 'btn', href: '#/mine'}, t('sell.toMine'))}));
        return;
      }
      loaded = item; formNode = form(item);
      fill(root, h('h1', {class: 'page-title'}, t('sell.edit')), formNode);
    } catch (e) { fill(root, errorState({title: t('state.errorTitle'), text: friendly(e), onRetry: start})); }
  }
  const unsubscribe = session.subscribe((_, reason) => {
    if (stopped || reason === 'refreshed') return;
    if (formNode && banner) {
      const me = session.get();
      // Someone else signed in: the kept listing and version belong to the previous user, so start over.
      if (me && owner && me.id !== owner) { formNode = null; banner = null; loaded = null; restore = null; photoSet?.clear(); photoSet = null; start(); return; }
      banner.hidden = Boolean(me);                   // same user (or signed out): keep the input and say what happened
      return;
    }
    start();
  });
  start();
  return {node: root, snapshot, destroy() { stopped = true; unsubscribe(); picker?.destroy(); }};
}
