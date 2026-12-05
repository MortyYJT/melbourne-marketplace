import {h} from '../dom.js';

// The live region exists from the start, so screen readers register it before the first message.
const region = document.body.appendChild(h('div', {class: 'toasts', role: 'status', 'aria-live': 'polite'}));

export function toast(message, {tone = 'info', ms = 4500} = {}) {
  const item = h('p', {class: `toast toast--${tone}`}, message);
  region.append(item);
  // Removal waits for the fade-out; the timer is the fallback when no transition runs (reduced motion, hidden tab).
  setTimeout(() => {
    item.addEventListener('transitionend', () => item.remove(), {once: true});
    item.classList.add('toast--leaving');
    setTimeout(() => item.remove(), 400);
  }, ms);
}
