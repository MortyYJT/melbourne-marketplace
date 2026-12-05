// The photo part of the sell form: add, preview, reorder, remove, retry. All state lives in the photo set
// (../photos.js), so a language switch can redraw this and hand the same set to the new page.
import {h, fill} from '../dom.js';
import {t} from '../i18n/index.js';
import {session, refresh} from '../session.js';
import {thumbPath, uploadPhoto, PhotoError} from '../photos.js';

/** Uploads with the signed-in user's token; one refresh and retry after a 401 (the same key, so it is the same upload). */
export async function uploadWithSession(blobs, options) {
  await session.ensureFresh();
  try { return await uploadPhoto(blobs, {...options, token: session.accessToken()}); }
  catch (error) {
    if (!(error instanceof PhotoError) || error.reason !== 'auth' || !session.get() || !await refresh()) throw error;
    return uploadPhoto(blobs, {...options, token: session.accessToken()});
  }
}

export function photoPicker(set, {onChange = () => {}} = {}) {
  const grid = h('ul', {class: 'photo-grid'});
  const notice = h('p', {class: 'field__hint', role: 'status'});
  const input = h('input', {class: 'visually-hidden', type: 'file', accept: 'image/*', multiple: true, tabIndex: -1, 'aria-hidden': 'true'});
  const addButton = h('button', {class: 'btn photo-add', type: 'button', onclick: () => input.click()}, t('photo.add'));
  input.addEventListener('change', () => {
    const left = set.add(input.files);
    input.value = '';
    notice.textContent = left ? t('photo.tooMany', {max: set.max}) : '';
  });

  function tile(item, index) {
    const last = index === set.items.length - 1;
    const control = (action, label, onclick, disabled = false) => h('button', {class: `photo-tile__btn photo-tile__btn--${action}`, type: 'button', 'aria-label': label, title: label, disabled, onclick, dataset: {key: `${action}:${item.id}`}},
      {move_left: '‹', move_right: '›', remove: '×'}[action]);
    const position = t('photo.position', {n: index + 1, total: set.items.length});
    const picture = item.preview ?? (item.ref && thumbPath(item.ref) && h('img', {src: thumbPath(item.ref), alt: '', loading: 'lazy', decoding: 'async', onerror: event => event.target.remove()}));
    const state = item.status === 'done' ? null
      : item.status === 'error' ? h('div', {class: 'photo-tile__state', role: 'alert'}, h('span', null, t(`photo.err.${item.reason}`)),
          item.reason !== 'decode' && h('button', {class: 'btn', type: 'button', onclick: () => set.retry(item.id), dataset: {key: `retry:${item.id}`}}, t('photo.retry')))
      : h('div', {class: 'photo-tile__state'}, item.status === 'uploading'
          ? [h('progress', {max: 1, value: item.progress || 0, 'aria-label': t('photo.uploading')}), h('span', null, `${Math.round((item.progress || 0) * 100)}%`)]
          : h('span', null, item.status === 'compressing' ? t('photo.compressing') : t('photo.waiting')));
    return h('li', {class: `photo-tile${item.status === 'error' ? ' photo-tile--error' : ''}`, 'aria-label': position},
      h('div', {class: 'photo-tile__img'}, picture || h('span', {class: 'photo-tile__missing'}, '?')),
      index === 0 && h('span', {class: 'badge photo-tile__cover'}, t('photo.cover')),
      state,
      h('div', {class: 'photo-tile__controls'},
        control('move_left', t('photo.moveEarlier', {n: index + 1}), () => set.move(item.id, -1), index === 0),
        control('move_right', t('photo.moveLater', {n: index + 1}), () => set.move(item.id, 1), last),
        control('remove', t('photo.remove', {n: index + 1}), () => set.remove(item.id))));
  }

  function draw() {
    // A redraw replaces the buttons; give keyboard focus back to the same control (or its sibling when it was disabled).
    const focused = document.activeElement?.dataset?.key;
    const id = focused?.split(':')[1];
    fill(grid, set.items.map(tile));
    addButton.disabled = set.items.length >= set.max;
    if (focused) {
      const next = grid.querySelector(`[data-key="${focused}"]:not(:disabled)`) ?? grid.querySelector(`[data-key$=":${id}"]:not(:disabled)`);
      next?.focus();
    }
    onChange();
  }
  const unsubscribe = set.subscribe(draw);
  draw();

  const node = h('div', {class: 'photos stack'},
    h('div', {class: 'field__label'}, t('sell.photosLabel'), ' ', h('span', {class: 'muted'}, t('photo.count', {n: set.items.length, max: set.max}))),
    set.items.length ? grid : null,
    h('div', {class: 'actions'}, addButton, input),
    h('p', {class: 'field__hint'}, t('sell.photos')), notice);
  // The count and the grid change with the set; rebuild the small header too.
  const stopCount = set.subscribe(() => {
    node.querySelector('.field__label .muted').textContent = t('photo.count', {n: set.items.length, max: set.max});
    if (set.items.length && !grid.isConnected) node.insertBefore(grid, node.querySelector('.actions'));
    if (!set.items.length) grid.remove();
  });
  return {node, destroy() { unsubscribe(); stopCount(); }};
}
