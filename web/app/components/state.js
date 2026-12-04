// Loading, empty and error states, written in plain language.
import {h} from '../dom.js';
import {glyph} from '../art.js';

export function skeletonCard() {
  return h('div', {class: 'card card--skeleton', 'aria-hidden': 'true'},
    h('div', {class: 'photo photo--card skeleton'}),
    h('div', {class: 'card__body'}, h('span', {class: 'skeleton skeleton--line skeleton--short'}), h('span', {class: 'skeleton skeleton--line'}), h('span', {class: 'skeleton skeleton--line skeleton--mid'})));
}

export function skeletonGrid(count = 8) {
  return h('div', {class: 'grid', 'aria-busy': 'true'}, Array.from({length: count}, skeletonCard));
}

export function emptyState({title, text, action}) {
  return h('div', {class: 'state'}, h('span', {class: 'state__icon'}, glyph('other', 36)), h('h2', null, title), h('p', null, text), action);
}

export function errorState({title = 'We couldn’t load this', text = 'Check your connection and try again.', onRetry}) {
  return h('div', {class: 'state state--error', role: 'alert'}, h('h2', null, title), h('p', null, text),
    onRetry && h('button', {class: 'btn btn--primary', type: 'button', onclick: onRetry}, 'Try again'));
}
