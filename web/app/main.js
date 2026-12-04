import {parse} from './router.js';
import {mountHeader} from './components/header.js';
import {homeView} from './views/home.js';
import {listingView} from './views/listing.js';
import {clear} from './dom.js';

const main = document.querySelector('#main');
let current = null;

function render() {
  current?.destroy?.();
  const route = parse();
  current = route.name === 'listing' ? listingView(route.id) : homeView(route.params);
  clear(main).append(current.node);
  document.title = route.name === 'listing' ? 'Listing · Melbourne Marketplace' : 'Melbourne Marketplace · second-hand finds around Melbourne';
  if (route.name === 'listing') scrollTo(0, 0);
}

mountHeader(document.querySelector('#site-header'));
addEventListener('hashchange', render);
render();
