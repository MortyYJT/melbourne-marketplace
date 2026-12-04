// Tiny DOM builder. Text always goes through text nodes, so listing data can never inject markup
// (the site's CSP also forbids inline scripts and style attributes).
const SVG = 'http://www.w3.org/2000/svg';

function apply(node, attrs) {
  for (const [name, value] of Object.entries(attrs || {})) {
    if (value == null || value === false) continue;
    if (name === 'class') node.setAttribute('class', value);
    else if (name === 'dataset') Object.assign(node.dataset, value);
    else if (name === 'vars') for (const [key, v] of Object.entries(value)) node.style.setProperty(key, v);
    else if (name.startsWith('on') && typeof value === 'function') node.addEventListener(name.slice(2), value);
    else if (name in node && !name.includes('-') && typeof value !== 'object' && node.namespaceURI !== SVG) node[name] = value;
    else node.setAttribute(name, value === true ? '' : value);
  }
}

function append(node, children) {
  for (const child of children.flat(Infinity)) {
    if (child == null || child === false) continue;
    node.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
}

export function h(tag, attrs, ...children) {
  const node = document.createElement(tag);
  apply(node, attrs);
  append(node, children);
  return node;
}

export function svg(tag, attrs, ...children) {
  const node = document.createElementNS(SVG, tag);
  apply(node, attrs);
  append(node, children);
  return node;
}

export function clear(node) { node.replaceChildren(); return node; }

/** Replace a node's content. Unlike Node.append, it skips false, null and undefined, so `cond && node` is safe. */
export function fill(node, ...children) { node.replaceChildren(); append(node, children); return node; }
