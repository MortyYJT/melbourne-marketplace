import {h, fill} from '../app/dom.js';
import {icon} from './appearance.js';
import {matches} from './suburbs.js';

export function suburbField(label, name, index, current, empty) {
  const id = 'areas-' + name;
  const value = h('input', {type:'hidden', name});
  const caption = h('span');
  const trigger = h('button', {type:'button', class:'select suburb-trigger', 'aria-expanded':'false',
    'aria-controls':id + '-menu', 'aria-haspopup':'dialog'}, icon('location', 16), caption, icon('next', 14));
  const search = h('input', {type:'search', role:'combobox', autocomplete:'off', placeholder:'输入地区名或邮编',
    'aria-label':'搜索地区', 'aria-autocomplete':'list', 'aria-expanded':'true', 'aria-controls':id});
  const heading = h('span', {role:'status'});
  const list = h('div', {id, role:'listbox', 'aria-label':'地区', class:'suburb-list'});
  const clear = empty && h('button', {type:'button', onmousedown:e => e.preventDefault(), onclick:() => choose('')}, empty);
  const menu = h('div', {id:id + '-menu', role:'dialog', 'aria-label':'选择地区', class:'suburb-menu', hidden:true},
    h('div', {class:'suburb-search'}, icon('search', 18), search),
    h('div', {class:'suburb-heading'}, heading, clear), list);
  const picker = h('div', {class:'suburb-picker'}, value, trigger, menu);
  let active, results;

  function update(next) {
    const selected = index.find(s => s.id === next);
    value.value = selected?.id || '';
    caption.textContent = selected?.label || empty || '选择地区';
    trigger.title = caption.textContent;
    trigger.setAttribute('aria-label', label + '，' + caption.textContent);
  }

  function close() {
    menu.hidden = true;
    trigger.setAttribute('aria-expanded', 'false');
  }

  function choose(next) {
    const changed = next !== value.value;
    update(next);
    close();
    trigger.focus({preventScroll:true});
    if (changed) value.dispatchEvent(new Event('change', {bubbles:true}));
  }

  function highlight(n) {
    list.children[active]?.classList.remove('active');
    active = n;
    const row = list.children[n];
    if (!row) return search.removeAttribute('aria-activedescendant');
    search.setAttribute('aria-activedescendant', row.id);
    row.classList.add('active');
    const top = row.offsetTop - list.offsetTop;
    if (top < list.scrollTop) list.scrollTop = top;
    else if (top + row.offsetHeight > list.scrollTop + list.clientHeight) {
      list.scrollTop = top + row.offsetHeight - list.clientHeight;
    }
  }

  function showResults() {
    const typing = Boolean(search.value.trim());
    results = matches(index, search.value);
    heading.textContent = typing ? (results.length ? results.length + ' 个匹配地区' : '未找到地区，试试英文名或邮编') : '常用地区';
    list.classList.toggle('common', !typing);
    fill(list, results.map((s, n) => h('div', {role:'option', id:id + '-' + n,
      'aria-selected':String(s.id === value.value), onmousedown:e => e.preventDefault(), onclick:() => choose(s.id)},
      h('span', null, s.name), h('small', null, s.postcode))));
    list.scrollTop = 0;
    highlight(typing && results.length ? 0 : -1);
  }

  function open() {
    menu.hidden = false;
    trigger.setAttribute('aria-expanded', 'true');
    const rect = trigger.getBoundingClientRect();
    const header = document.querySelector('.site-header').getBoundingClientRect();
    const above = rect.top - Math.max(0, header.bottom);
    const below = innerHeight - rect.bottom;
    const upwards = below < 350 && above > below;
    menu.classList.toggle('above', upwards);
    menu.style.maxHeight = (upwards ? above : below) - 16 + 'px';
    const left = Math.min(rect.left, innerWidth - menu.offsetWidth - 12);
    menu.style.left = Math.max(12, left) - rect.left + 'px';
    search.value = '';
    showResults();
    search.focus({preventScroll:true});
  }

  trigger.onclick = () => menu.hidden ? open() : close();
  trigger.onkeydown = event => {
    if (event.key === 'ArrowDown') {
      event.preventDefault();
      open();
      if (results.length) highlight(0);
    }
  };
  search.oninput = event => {
    event.stopPropagation();
    showResults();
  };
  search.onkeydown = event => {
    if (event.isComposing) return;
    if (event.key === 'Enter') {
      event.preventDefault();
      if (results[active]) choose(results[active].id);
    } else if (['ArrowDown','ArrowUp'].includes(event.key) && results.length) {
      event.preventDefault();
      const step = event.key === 'ArrowDown' ? 1 : -1;
      highlight(active < 0 && step < 0 ? results.length - 1 : (active + step + results.length) % results.length);
    }
  };
  picker.onkeydown = event => {
    if (event.key === 'Escape' && !menu.hidden) {
      event.preventDefault();
      close();
      trigger.focus({preventScroll:true});
    }
  };
  picker.addEventListener('focusout', event => {
    if (!picker.contains(event.relatedTarget)) close();
  });
  update(current);
  return {field:h('div', {class:'field'}, label, picker), value, update};
}
