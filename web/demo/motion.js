const reduceMotion = matchMedia('(prefers-reduced-motion: reduce)');

export function positionLine(tabs) {
  const active = tabs.querySelector('[aria-current]');
  const line = tabs.querySelector('.tab-line');
  line.hidden = !active;
  if (!active) return;
  line.style.transform = 'translateX(' + active.offsetLeft + 'px)';
  line.style.width = active.offsetWidth + 'px';
}

// Keep keyed rows at their previous visual positions for the first frame.
// The browser already knows their final layout, including any changes in height.
export function positions(parent) {
  const before = new Map();
  if (!reduceMotion.matches) {
    for (const row of parent.querySelectorAll('[data-key]')) {
      before.set(row.dataset.key, row.getBoundingClientRect());
    }
  }
  return before;
}

export function settle(parent, before) {
  if (reduceMotion.matches) return;
  for (const row of parent.querySelectorAll('[data-key]')) {
    const from = before.get(row.dataset.key);
    const to = row.getBoundingClientRect();
    if (!from) {
      row.classList.add('arrive');
    } else if (from.left !== to.left || from.top !== to.top) {
      const offset = 'translate(' + (from.left - to.left) + 'px,' + (from.top - to.top) + 'px)';
      row.animate([{transform:offset}, {transform:'none'}], {duration:180, easing:'cubic-bezier(.2,.8,.2,1)'});
    }
  }
}

export function updateResults(current, next, sameQuery) {
  const before = sameQuery && positions(current);
  const oldSteps = new Map([...current.querySelectorAll('.progress')].map(bar =>
    [bar.dataset.trade, bar.querySelector('[aria-current]').textContent]));
  const unread = new Set([...current.querySelectorAll('.unread')].map(row => row.dataset.key));
  current.replaceChildren(...next.childNodes);
  if (sameQuery) {
    settle(current, before);
    for (const row of current.querySelectorAll('.notice:not(.unread)')) {
      if (unread.has(row.dataset.key)) row.classList.add('just-read');
    }
  } else {
    for (const child of current.children) child.classList.add('arrive');
  }
  for (const bar of current.querySelectorAll('.progress')) {
    const step = bar.querySelector('[aria-current]');
    if (oldSteps.get(bar.dataset.trade) !== step.textContent) {
      step.classList.add('advance');
      bar.previousElementSibling.classList.add('arrive');
    }
  }
}

// Decode before swapping. A later click supersedes this request even if it decodes first.
const requested = new WeakMap();
export async function swapPhoto(frame, image) {
  requested.set(frame, image);
  if (frame.lastElementChild?.src === image.src) return;
  try {
    await image.decode();
  } catch {
    // Keep the last usable photo when loading fails.
    return;
  }
  if (requested.get(frame) !== image || !frame.isConnected) return;
  const old = frame.lastElementChild;
  if (old?.tagName !== 'IMG' || reduceMotion.matches) {
    frame.replaceChildren(image);
    return;
  }
  old.className = 'outgoing fading';
  old.alt = '';
  image.className = 'incoming';
  frame.replaceChildren(old, image);
  await Promise.allSettled(image.getAnimations().map(a => a.finished));
  old.remove();
}
