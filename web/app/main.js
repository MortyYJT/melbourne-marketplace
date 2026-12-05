import {parse, isRoute} from './router.js';
import {mountHeader} from './components/header.js';
import {homeView} from './views/home.js';
import {listingView} from './views/listing.js';
import {sellView} from './views/sell.js';
import {mineView} from './views/mine.js';
import {dealsView} from './views/deals.js';
import {clear, h, fill} from './dom.js';
import {t, onLangChange} from './i18n/index.js';

const main = document.querySelector('#main');
let current = null;
let redrawHeader = () => {};

const VIEWS = {home: route => homeView(route.params), listing: (route, ctx) => listingView(route.id, ctx), sell: (route, ctx) => sellView(route.id, ctx), mine: route => mineView(route.params), deals: route => dealsView(route.params)};
const TITLES = {home: 'title.home', listing: 'title.listing', sell: 'title.sell', mine: 'title.mine', deals: 'title.deals'};

const setTitle = text => { document.title = text; };

const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)');

/** Page change: a cross-fade through the View Transitions API, a fade-in of main without it, nothing with reduced motion. */
function transition(swap) {
  if (reducedMotion.matches) return swap();
  if (document.startViewTransition) return void document.startViewTransition(swap);
  swap();
  main.classList.remove('page-in');
  void main.offsetWidth;   // restart the animation when pages change quickly
  main.classList.add('page-in');
}

function render({moveFocus = false, restore = null, animate = false} = {}) {
  current?.destroy?.();
  const route = parse();
  const view = current = VIEWS[route.name](route, {setTitle, restore});
  setTitle(t(route.name === 'sell' && route.id ? 'title.edit' : TITLES[route.name]));   // a view may set a better one later
  const swap = () => {
    if (view !== current) return;   // a newer page replaced this one before the transition ran
    fill(main, view.node);
    if (route.name !== 'home') scrollTo(0, 0);
    if (moveFocus) main.focus({preventScroll: true});   // a new page: keyboard and screen-reader users start at its top
  };
  animate ? transition(swap) : swap();
}

/** Static page chrome that index.html carries in the markup. */
function translateShell() {
  document.querySelector('.skip').textContent = t('skip');
  const footer = document.querySelector(".site-footer__inner");
  footer.replaceChildren(h('p', null, t('footer.note')));
}

redrawHeader = mountHeader(document.querySelector('#site-header'));
translateShell();
// A language switch redraws the page in the new language; a form in progress hands over what was typed.
onLangChange(() => { const restore = current?.snapshot?.() ?? null; redrawHeader(); translateShell(); render({restore}); });
addEventListener('hashchange', () => { if (isRoute()) render({moveFocus: true, animate: true}); });   // other hashes (the skip link) are not routes
document.querySelector('.skip').addEventListener('click', event => { event.preventDefault(); main.focus(); });
render();
