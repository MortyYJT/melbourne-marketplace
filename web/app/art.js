// Listing photo slot. A listing without a photo (or with a file that will not load) gets a neutral placeholder
// with a category icon: colour is kept for meaning, so placeholders carry none.
import {h, svg} from './dom.js';
import {photoPath, thumbPath} from './photos.js';

const GLYPHS = {
  furniture: ['M4 11a3 3 0 0 1 3-3h10a3 3 0 0 1 3 3v5H4z', 'M2 12.5v5.5h2', 'M22 12.5v5.5h-2', 'M6 18v2.5', 'M18 18v2.5'],
  electronics: ['M5 6.5h14v9H5z', 'M2.5 18.5h19', 'M9.5 18.5l.6-3h3.8l.6 3'],
  clothing: ['M8.5 4 3 7l2 4 3-1v10h8V10l3 1 2-4-5.5-3a3.5 3.5 0 0 1-7 0z'],
  books: ['M6 3.5h11.5v17H6z', 'M6 16.5h11.5', 'M9.5 7h5'],
  sports: ['M6 17a3.5 3.5 0 1 0 0-.01', 'M18 17a3.5 3.5 0 1 0 0-.01', 'M6 17l4-8.5h5.5l2.5 8.5', 'M10 8.5l3 8.5', 'M8.5 6h3'],
  home: ['M8 3.5h8l2 8H6z', 'M12 11.5v8', 'M8.5 21h7'],
  kids: ['M4 12h8v8H4z', 'M12 12h8v8h-8z', 'M8 4h8v8H8z'],
  other: ['M3 12.5V4h8.5L21 13.5 13.5 21z', 'M7.5 8.5a1 1 0 1 0 0-.01']
};

export function glyph(category, size = 24) {
  const paths = GLYPHS[category] || GLYPHS.other;
  return svg('svg', {viewBox: '0 0 24 24', width: size, height: size, fill: 'none', stroke: 'currentColor', 'stroke-width': 1.4,
    'stroke-linecap': 'round', 'stroke-linejoin': 'round', 'aria-hidden': 'true', focusable: 'false'}, paths.map(d => svg('path', {d})));
}

/**
 * One photo slot: the picture of `item.imageRefs[index]` (the thumbnail in cards and rows, the large image for `hero`),
 * or the neutral category placeholder when the listing has no photo or the file cannot be loaded.
 * @param {{category: string, id: string, imageRefs?: string[]}} item
 * @param {{alt?: string, size?: 'card'|'hero', index?: number}} options  alt is empty for decorative use
 */
export function photo(item, {alt = '', size = 'card', index = 0} = {}) {
  const ref = (item.imageRefs || [])[index] || '';
  const url = size === 'hero' ? photoPath(ref) : thumbPath(ref);
  const box = h('div', {class: `photo photo--${size}`});
  const placeholder = () => {
    box.classList.remove('photo--loading');
    box.replaceChildren(h('span', {class: 'photo__glyph'}, glyph(item.category, size === 'hero' ? 72 : 44)));
    if (alt) { box.setAttribute('role', 'img'); box.setAttribute('aria-label', alt); }
  };
  if (url) {
    box.classList.add('photo--loading');
    box.append(h('img', {src: url, alt, loading: 'lazy', decoding: 'async', onload: () => box.classList.remove('photo--loading'), onerror: placeholder}));
  } else placeholder();
  return box;
}
