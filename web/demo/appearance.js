import {h, fill, svg} from '../app/dom.js';

const paths = {
  search: 'M17 17l4 4M19 10.5a8.5 8.5 0 1 1-17 0 8.5 8.5 0 0 1 17 0',
  location: 'M20 10c0 6-8 12-8 12S4 16 4 10a8 8 0 0 1 16 0M15 10a3 3 0 1 0-6 0 3 3 0 0 0 6 0',
  grid: 'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
  add: 'M4 12h16M12 4v16',
  user: 'M17 7a5 5 0 1 1-10 0 5 5 0 1 1 10 0M3 22v-2a9.5 7 0 0 1 18 0v2',
  contact: 'M4 5h16a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2M10 10a2 2 0 1 1-4 0 2 2 0 0 1 4 0M5 16a3 3 0 0 1 6 0M14 10h5m-5 4h3',
  logout: 'M10 3H4v18h6M9 12h12l-4-4m4 4-4 4',
  lock: 'M5 10h14v11H5zM8 10V7a4 4 0 0 1 8 0v3M12 15v2',
  trash: 'M3 6h18M6 6l1 15h10l1-15M9 6V3h6v3m-5 4v7m4-7v7',
  refresh: 'M20 10a8 8 0 0 0-14-4L3 9m0-5v5h5m-4 5a8 8 0 0 0 14 4l3-3m0 5v-5h-5',
  offer: 'M4 3h16v15H9l-5 4zM15 7h-4a1.75 1.75 0 0 0 0 3.5h2a1.75 1.75 0 0 1 0 3.5H9m3-8.5V7m0 7v1.5',
  message: 'M5 18a9 9 0 1 1 5 3l-7 1zM8 11h8M8 15h4',
  trades: 'M3 7h17l-4-4M21 17H4l4 4',
  filter: 'M3 6h5m4 0h9M3 17h10m4 0h4M8 4h4v4H8zM13 15h4v4h-4z',
  previous: 'M15 5l-7 7 7 7',
  next: 'M9 5l7 7-7 7',
  camera: 'M8 6l2-3h4l2 3h4a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2zM16 13a4 4 0 1 1-8 0 4 4 0 1 1 8 0',
  image: 'M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2zM3 17l5-5 4 4 4-5 5 6M11 8a1.5 1.5 0 1 1-3 0 1.5 1.5 0 0 1 3 0',
  tag: 'M3 4a1 1 0 0 1 1-1h8l9 9-9 9-9-9zM9 8a1 1 0 1 1-2 0 1 1 0 1 1 2 0',
  sheet: 'M5 3h14v18H5zM9 8h6m-6 4h6m-6 4h4',
  eye: 'M2 12s3-7 10-7 10 7 10 7-3 7-10 7-10-7-10-7zM15 12a3 3 0 1 1-6 0 3 3 0 0 1 6 0',
  heart: 'M12 21 3.8 13C-2 7 6 0 12 6c6-6 14 1 8.2 7z',
  info: 'M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0M12 11v5m0-9v.5',
  check: 'M4 12l5 5L20 6',
  send: 'M21 3 3 10l8 3 3 8zM11 13 21 3',
  expand: 'M8 3H3v5M16 3h5v5M3 16v5h5M21 16v5h-5',
  moon: 'M21 14A9 9 0 1 1 10 3a8 8 0 0 0 11 11Z',
  sun: 'M16 12a4 4 0 1 1-8 0 4 4 0 0 1 8 0M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.5 1.5m11 11L19 19m0-14-1.5 1.5m-11 11L5 19',
  clock: 'M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0M12 6v6l4 2'
};

export function icon(name, size = 18) {
  return svg('svg', {width: size, height: size, viewBox: '0 0 24 24', fill: 'none',
    stroke: 'currentColor', 'stroke-width': 1.8, 'stroke-linejoin': 'round',
    'stroke-linecap': 'round', 'aria-hidden': 'true'}, svg('path', {d: paths[name]}));
}

const systemDark = matchMedia('(prefers-color-scheme: dark)');
export const themeButton = h('button', {type:'button', id:'theme'});
const root = document.documentElement;
const isDark = () => root.dataset.theme ? root.dataset.theme === 'dark' : systemDark.matches;

function updateThemeButton() {
  const dark = isDark();
  themeButton.title = dark ? '切换到浅色模式' : '切换到深色模式';
  themeButton.setAttribute('aria-label', themeButton.title);
  fill(themeButton, icon(dark ? 'sun' : 'moon', 21));
}

let themeTransition;
themeButton.onclick = () => {
  // Fade the rendered palettes together so the foreground and surface always change as a pair.
  const change = () => {
    root.classList.add('color-switch');
    root.dataset.theme = isDark() ? 'light' : 'dark';
    updateThemeButton();
    requestAnimationFrame(() => requestAnimationFrame(() => root.classList.remove('color-switch')));
  };
  themeTransition?.skipTransition();
  if (document.startViewTransition && !matchMedia('(prefers-reduced-motion: reduce)').matches) {
    themeTransition = document.startViewTransition(change);
    // Skipping a pending snapshot rejects ready, but the requested theme still applies.
    themeTransition.ready.catch(error => {
      if (error.name !== 'AbortError') throw error;
    });
  } else change();
};
systemDark.addEventListener('change', updateThemeButton);
updateThemeButton();
