import {parse} from './router.js';
import {mountHeader} from './components/header.js';
import {homeView} from './views/home.js';
import {listingView} from './views/listing.js';
import {sellView} from './views/sell.js';
import {mineView} from './views/mine.js';
import {dealsView} from './views/deals.js';
import {clear, h} from './dom.js';
import {t, onLangChange} from './i18n/index.js';

const main = document.querySelector('#main');
let current = null;
let redrawHeader = () => {};

const VIEWS = {home: route => homeView(route.params), listing: route => listingView(route.id), sell: route => sellView(route.id), mine: route => mineView(route.params), deals: route => dealsView(route.params)};
const TITLES = {home: 'title.home', listing: 'title.listing', sell: 'title.sell', mine: 'title.mine', deals: 'title.deals'};

function render() {
  current?.destroy?.();
  const route = parse();
  current = VIEWS[route.name](route);
  clear(main).append(current.node);
  document.title = t(route.name === 'sell' && route.id ? 'title.edit' : TITLES[route.name]);
  if (route.name !== 'home') scrollTo(0, 0);
}

/** Static page chrome that index.html carries in the markup. */
function translateShell() {
  document.querySelector('.skip').textContent = t('skip');
  const footer = document.querySelector(".site-footer__inner");
  footer.replaceChildren(h('p', null, t('footer.note')), h('p', null, h('a', {href: 'about.html'}, t('footer.about')), ' · ', h('a', {href: 'https://github.com/MortyYJT/melbourne-marketplace'}, 'GitHub')));
}

redrawHeader = mountHeader(document.querySelector('#site-header'));
translateShell();
onLangChange(() => { redrawHeader(); translateShell(); render(); });
addEventListener('hashchange', render);
render();
