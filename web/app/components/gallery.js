// Detail-page pictures: the large photo and, when there are several, a strip of thumbnails to pick from.
import {h} from '../dom.js';
import {photo} from '../art.js';
import {photoPath} from '../photos.js';
import {t} from '../i18n/index.js';

export function gallery(item, {alt}) {
  const shown = (item.imageRefs || []).map((ref, index) => (photoPath(ref) ? index : -1)).filter(index => index >= 0);
  if (shown.length <= 1) return photo(item, {size: 'hero', alt, index: shown[0] ?? 0});
  let current = shown[0], main = photo(item, {size: 'hero', alt, index: current});
  const buttons = shown.map((index, position) => h('button', {class: 'gallery__thumb', type: 'button',
    'aria-label': t('detail.photoOf', {n: position + 1, total: shown.length}), 'aria-pressed': position === 0,
    onclick: () => {
      if (index === current) return;
      current = index;
      const next = photo(item, {size: 'hero', alt, index});
      next.classList.add('photo--swap');
      main.replaceWith(next); main = next;
      buttons.forEach((button, i) => button.setAttribute('aria-pressed', String(shown[i] === current)));
    }}, photo(item, {index})));
  return h('div', {class: 'gallery'}, main, h('div', {class: 'gallery__thumbs'}, buttons));
}
