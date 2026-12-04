import {h} from '../dom.js';

// The live region exists from the start, so screen readers register it before the first message.
const region = document.body.appendChild(h('div', {class: 'toasts', role: 'status', 'aria-live': 'polite'}));

export function toast(message, {tone = 'info', ms = 4500} = {}) {
  const item = h('p', {class: `toast toast--${tone}`}, message);
  region.append(item);
  setTimeout(() => { item.classList.add('toast--leaving'); setTimeout(() => item.remove(), 260); }, ms);
}
