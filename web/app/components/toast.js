import {h} from '../dom.js';

let region;
export function toast(message, {tone = 'info', ms = 4500} = {}) {
  region ||= document.body.appendChild(h('div', {class: 'toasts', role: 'status', 'aria-live': 'polite'}));
  const item = h('p', {class: `toast toast--${tone}`}, message);
  region.append(item);
  setTimeout(() => { item.classList.add('toast--leaving'); setTimeout(() => item.remove(), 260); }, ms);
}
