import {h, fill, svg} from '../app/dom.js';
import {glyph} from '../app/art.js';
import {compress, PhotoError} from '../app/photos.js';
import {toast} from '../app/components/toast.js';
import {confirmDialog} from '../app/components/confirm.js';
import {user, restore, login, logout, request, post, upload, saveProfile} from './session.js';
import {samples, findSamples, groups, areas} from './showcase.js';
import {remaining, purchaseAction, comparison, dollars, draftBody, publish, offer, accept, reserve, complete, roundBody, offerVersion,
  queryFor, noticeRoute, tradeState, completionWarning} from './market.js';

const main = document.querySelector('#main');
const nav = document.querySelector('#nav');
const primary = 'btn btn--primary';
const channels = {WECHAT: '微信', EMAIL: '邮箱', PHONE: '电话', WHATSAPP: 'WhatsApp'};
const wear = {LIKE_NEW: '几乎全新', NEW: '全新', LIGHT_WEAR: '轻微使用痕迹', VISIBLE_WEAR: '明显磨损', HEAVY_WEAR: '重度磨损'};
const functions = {WORKING: '正常使用', UNTESTED: '未测试', NOT_APPLICABLE: '不适用', PARTIAL: '部分功能异常', NOT_WORKING: '无法使用'};
const delivery = {PUBLIC_MEETUP: '公共场所面交', PICKUP: '自提', SELLER_DELIVERY: '卖家送达'};
const states = {AVAILABLE: '在售', SOLD: '已售出', DRAFT: '草稿', OFFLINE: '已下架', RESERVED: '已预订',
  PENDING_SELLER: '等待卖家回应', PENDING_BUYER: '等待买家回应', ACCEPTED: '已接受', REJECTED: '已拒绝',
  WITHDRAWN: '已撤回', EXPIRED: '已过期', CLOSED: '已关闭', PENDING_CONFIRMATION: '等待买家确认预订',
  PENDING_COMPLETION: '等待另一方确认完成', COMPLETED: '交易已完成', CANCELLED: '已取消'};
const price = value => value == null ? '未定价' : value === 0 ? '免费' : 'A$' + dollars(value);
const box = (style, ...children) => h('div', {class: style}, children);
const link = (text, route, style) => h('a', {href: '#' + route, class: style}, text);
const field = (text, control) => h('label', {class: 'field'}, text, control);
const input = (name, attrs) => h('input', {name, class: 'input', required: true, ...attrs});
const submit = (text, attrs) => h('button', {type: 'submit', class: primary, ...attrs}, text);
const time = iso => new Date(iso).toLocaleString('zh-CN', {timeZone: 'Australia/Melbourne', hour12: false}) + '（墨尔本）';
const ask = (title, text, yes) => confirmDialog({title, text, yes, no: '返回'});
const disclosure = '留言会永久保留在双方的出价记录中，请勿填写联系方式或私人地址。';

function checks(name, options, selected = []) {
  return box('actions', Object.entries(options).map(([value, text]) => h('label', {class: 'choice'},
    h('input', {type: 'checkbox', name, value, checked: selected.includes(value)}), text)));
}

function pager(page, route, params = new URLSearchParams()) {
  if (!page.nextCursor && !params.has('cursor')) return null;
  const first = new URLSearchParams(params);
  first.delete('cursor');
  const next = new URLSearchParams(first);
  next.set('cursor', page.nextCursor);
  return box('pager', params.has('cursor') && link('回到第一页', route + '?' + first, 'btn'),
    page.nextCursor && link('下一页', route + '?' + next, 'btn'));
}

async function mutate(path, method, body) {
  await request(path, method, body);
  await render();
}

const title = (text, symbol) => h('h1', {class: 'page-title'}, symbol && icon(symbol, 24), text);
const label = text => h('span', {class: 'badge'}, text);
const note = text => h('p', {class: 'muted'}, text);

function select(name, options, current) {
  return h('select', {name, class: 'select', required: !Object.hasOwn(options, '')}, Object.entries(options).map(
    ([value, text]) => h('option', {value, selected: value === current}, text)));
}

function message(error) {
  if (error instanceof PhotoError) return '无法处理照片，请换一张 JPEG、PNG 或 WebP 图片。';
  if (error instanceof TypeError) return '连接失败，请稍后重试原操作。';
  const codes = {
    LAST_CONTACT_REQUIRED: '请为进行中的交易保留至少一种有效联系方式。',
    REQUEST_IN_PROGRESS: '上一次请求正在处理，请稍后重试原操作。',
    MANUAL_SALE_NOT_ALLOWED: '仅可将双方未按时确认完成的原商品标为已售。',
    ACCOUNT_CONFLICT: '该邮箱已注册，请登录。', ACTIVE_OFFER_EXISTS: '你已出过价，请到“我的交易”查看。',
    LISTING_OCCUPIED: '商品已被预订。', STALE_VERSION: '已刷新最新状态，请重新核对后操作。',
    DEADLINE_PASSED: '已超过操作期限，请刷新。', VALIDATION_FAILED: '请检查填写的内容后重试。',
    UNAUTHENTICATED: '请检查邮箱和密码，或重新登录。', FORBIDDEN: '本次操作未获授权，请重新登录。',
    DEPENDENCY_UNAVAILABLE: '服务暂时不可用，请稍后重试。', NOT_FOUND: '内容不可见或已失效，请刷新。'
  };
  return codes[error.code] || (error.status ? '操作失败，请刷新后重试。' : error.message);
}

let busy = false;
async function run(button, action) {
  if (busy) return;
  busy = true;
  const controls = main.querySelectorAll('button:enabled');
  for (const control of controls) control.disabled = true;
  button.setAttribute('aria-busy', 'true');
  try {
    await action();
  } catch (error) {
    if (error.draftId) go('listing/' + error.draftId);
    else if (error.status === 409 && error.code !== 'REQUEST_IN_PROGRESS' && error.code !== 'ACCOUNT_CONFLICT') {
      await render();
    } else if (error.status === 401 && !user) go('login');
    toast(message(error));
  } finally {
    busy = false;
    for (const control of controls) control.disabled = false;
    button.removeAttribute('aria-busy');
  }
}

function button(text, action, style = 'btn') {
  return h('button', {type: 'button', class: style, onclick: event => run(event.currentTarget, action)}, text);
}

function form(style, action, ...fields) {
  return h('form', {class: style, onsubmit(event) {
    event.preventDefault();
    const fields = new FormData(event.target);
    const data = Object.fromEntries(fields);
    for (const group of event.target.querySelectorAll('input[type=checkbox]')) data[group.name] = fields.getAll(group.name);
    const trigger = event.submitter || event.target.querySelector('[type=submit]');
    run(trigger, () => action(data, trigger.value));
  }}, fields);
}

function authPage(register, next) {
  return box('auth stack', title(register ? '注册账号' : '登录集市', 'user'),
    note('登录邮箱不会自动作为交易联系方式分享。'),
    form('stack', async fields => {
      await login(fields);
      go(next && /^[0-9a-f-]{36}$/.test(next) ? 'listing/' + next : 'account');
    },
    register && field('昵称', input('displayName', {autoComplete: 'nickname'})),
    field('邮箱', input('email', {type: 'email', autoComplete: 'username', placeholder: 'name@example.com'})),
    field('密码', input('password', {type: 'password', autoComplete: register ? 'new-password' : 'current-password'})),
    submit([icon('user'), register ? '注册并登录' : '登录'])),
    register ? link('已有账号？登录', 'login') : link('第一次来？注册账号', 'register'));
}

function profileHeader() {
  const shortcuts = [
    ['mine', 'tag', '我的发布'], ['favorites', 'heart', '我的收藏'],
    ['outgoing', 'offer', '我的报价'], ['trades', 'trades', '我的交易']
  ];
  return box('profile-header',
    box('identity', box('seller-icon', icon('user', 30)),
      box('identity-copy', h('strong', null, user.displayName), note(user.email),
        user.defaultSuburbId && box('profile-location', icon('location', 15), suburbs[user.defaultSuburbId]))),
    h('nav', {class:'profile-links', 'aria-label':'我的集市'}, shortcuts.map(([route, symbol, name]) =>
      link([icon(symbol, 24), name], route))));
}

function profileForm() {
  return form('panel', async fields => {
    if (!fields.defaultSuburbId) delete fields.defaultSuburbId;
    await saveProfile(fields);
    toast('资料已保存');
    await render();
  }, sectionHeading('user', '个人资料'),
  field('昵称', input('displayName', {value: user.displayName, autoComplete:'nickname'})),
  field('默认区域', select('defaultSuburbId', user.defaultSuburbId ? suburbs : {'':'未设置', ...suburbs}, user.defaultSuburbId)),
  note('发布商品时会自动填入默认区域，你可以随时调整。'),
  submit([icon('check'), '保存资料']));
}

function contactForm(contacts) {
  const saved = Object.fromEntries(contacts.map(c => [c.channel, c.value]));
  const channel = select('channel', channels, contacts[0]?.channel);
  const value = input('value', {value: saved[channel.value] || '', placeholder: '填写联系方式'});
  channel.onchange = () => { value.value = saved[channel.value] || ''; };
  return form('panel', async ({channel, value}) => {
    await request('/users/me/contacts/' + channel, 'PUT', {value});
    toast('联系方式已保存');
    await render();
  }, sectionHeading('contact', '联系方式'),
  box('contact-fields', field('联系渠道', channel), field('联系方式', value)),
  contacts.map(c => box('contact-row', label(channels[c.channel]), h('span', null, c.value),
    button([icon('trash', 16), '移除'], async () => {
      if (await ask('移除' + channels[c.channel], '这会隐藏该渠道。有效授权期内重新添加后，对方仍可查看。', '确认移除')) {
        await mutate('/users/me/contacts/' + c.channel, 'DELETE');
      }
    }, 'btn btn--quiet'))),
  box('contact-hint', icon('lock', 16), note('交易前请至少保存一种联系方式。确认预订后，双方才能查看彼此选择分享的联系方式。')),
  submit([icon('check'), '保存联系方式']));
}

async function account() {
  const [contacts, risk] = await Promise.all([request('/users/me/contacts'), request('/users/me/risk'), catalog()]);
  return box('profile stack',
    box('panel__status', title('个人中心', 'user'), button([icon('logout'), '退出登录'], async () => {
      await logout();
      go('market');
    }, 'btn btn--quiet')),
    profileHeader(),
    box('profile-settings', profileForm(), contactForm(contacts)),
    box('panel history', sectionHeading('clock', '取消记录'),
      box('actions', h('strong', null, '近 30 天主动取消 ' + risk.count30Days + ' 次'),
        risk.active ? label('当前有频繁取消提示') : note('当前没有频繁取消提示。')),
      risk.nextExpiryAt && note('下一条记录到期时间 ' + time(risk.nextExpiryAt)),
      h('details', null, h('summary', null, '哪些取消会计入？'),
        note('卖家接受出价后、买家确认预订后，主动取消才计入。拒绝、撤回或超时不计。达到 ' + risk.threshold +
          ' 次时向交易对方提示，降至 ' + (risk.threshold - 1) + ' 次或更少后解除，不影响排序和使用。'))));
}

const preview = new URLSearchParams(location.search).has('preview');
const modes = {NEGOTIABLE: '可议价', FIXED: '一口价', FREE: '免费送'};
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

function icon(name, size = 18) {
  return svg('svg', {width: size, height: size, viewBox: '0 0 24 24', fill: 'none',
    stroke: 'currentColor', 'stroke-width': 1.8, 'stroke-linejoin': 'round',
    'stroke-linecap': 'round', 'aria-hidden': 'true'}, svg('path', {d: paths[name]}));
}

const systemDark = matchMedia('(prefers-color-scheme: dark)');
const themeButton = h('button', {type:'button', id:'theme'});
const root = document.documentElement;
const isDark = () => root.dataset.theme ? root.dataset.theme === 'dark' : systemDark.matches;

function updateThemeButton() {
  const dark = isDark();
  themeButton.title = dark ? '切换到浅色模式' : '切换到深色模式';
  themeButton.setAttribute('aria-label', themeButton.title);
  fill(themeButton, icon(dark ? 'sun' : 'moon', 21));
}

themeButton.onclick = () => {
  // Switch text and surfaces together without tweening through low-contrast colors.
  root.classList.add('color-switch');
  root.dataset.theme = isDark() ? 'light' : 'dark';
  updateThemeButton();
  requestAnimationFrame(() => requestAnimationFrame(() => root.classList.remove('color-switch')));
};
systemDark.addEventListener('change', updateThemeButton);
updateThemeButton();

let categories, browseCategories, suburbs, roots;
async function catalog() {
  if (categories) return;
  const [items, places] = preview ? [groups, areas] : await Promise.all([request('/categories'), request('/suburbs')]);
  roots = groups.filter(g => !g.parentId && items.some(i => i.id === g.id));
  const names = items.map(c => [c.id, c.nameZh + ' · ' + c.nameEn]);
  browseCategories = Object.fromEntries(names);
  categories = Object.fromEntries(names.filter((_, i) => items[i].parentId));
  suburbs = Object.fromEntries(places.map(s => [s.id, s.name.replace(' (Vic.)', '') + ' ' + s.postcode]));
}

function photo(image, alt = '') {
  return box(alt ? 'photo photo--hero' : 'photo', image ? h('img', {
    src: image.url, alt, loading: alt ? 'eager' : 'lazy', decoding: 'async',
    onerror(event) { event.target.replaceWith(glyph('other', 44)); }
  }) : glyph('other', 44));
}

function priceModeLabel(mode) {
  return mode && mode !== 'FREE' && h('span', {class: 'mode ' + mode}, modes[mode]);
}

function sectionHeading(symbol, text) {
  return h('h2', {class:'listing-heading'}, icon(symbol, 20), text);
}

function card(item, returnTo = '') {
  const where = suburbs[item.suburbId]?.replace(/ \d{4}$/, '');
  const distance = item.distanceMeters == null ? '' : ' · ' + (item.distanceMeters / 1000).toFixed(1) + ' km';
  const name = item.title || '未命名商品';
  const route = item.sample ? 'sample/' + item.id : 'listing/' + item.listingId;
  const accessibleName = item.sample ? '演示商品，' + name + '，' + price(item.priceCents) : name;
  return h('a', {class: 'card', href: '#' + route + returnTo, 'aria-label': accessibleName},
    photo(item.cover), item.sample && h('span', {class:'sample-mark'}, '演示'),
    item.status !== 'AVAILABLE' && label(states[item.status]),
    box('card__body', box('card__title', name),
      box('card-cost', box(item.priceMode === 'FREE' ? 'card__price free' : 'card__price', price(item.priceCents)),
        priceModeLabel(item.priceMode)),
      box('card__meta', where && [icon('location', 14), where, distance],
        h('span', null, wear[item.appearance]))));
}

function marketRoute(params, changes) {
  const next = new URLSearchParams(params);
  next.delete('cursor');
  for (const [key, value] of Object.entries(changes)) {
    if (value) next.set(key, value);
    else next.delete(key);
  }
  return next.size ? 'market?' + next : 'market';
}

function searchBar(params) {
  return form('search', ({q}) => go(marketRoute(params, {q: q.trim()})),
    icon('search', 21), input('q', {type: 'search', 'aria-label': '搜索商品', required: false,
      placeholder: '搜索商品、品牌或分类', value: params.get('q') || ''}), submit('搜索'));
}

function filters(params) {
  const current = name => params.get(name) || '';
  const category = current('category');
  const tabs = [{id:'', code:'grid', nameZh:'全部分类'}, ...roots];
  const money = name => input(name, {inputMode:'decimal', required:false, placeholder: name === 'minPrice' ? '最低价' : '最高价',
    'aria-label': name === 'minPrice' ? '最低价（澳元）' : '最高价（澳元）',
    value: params.has(name + 'Cents') ? dollars(params.get(name + 'Cents')) : ''});
  const origin = select('suburb', {'':'全部区域', ...suburbs}, current('suburb'));
  const radius = select('radiusMeters', {'':'不限距离', 2000:'2 km', 5000:'5 km', 10000:'10 km', 30000:'30 km'}, current('radiusMeters'));
  const sorting = select('sort', {'':'默认排序', NEWEST:'最近发布', RELEVANCE:'相关度', PRICE_ASC:'价格从低到高',
    PRICE_DESC:'价格从高到低', DISTANCE:'离我最近'}, current('sort'));
  const apply = fields => {
    const query = queryFor({...fields, q: current('q')});
    if (current('source')) query.set('source', current('source'));
    go(marketRoute(query, {}));
  };
  const drawer = box('filter-drawer', box('filter-clip',
    box('more', field('细分类', select('category', {'':'全部分类', ...browseCategories}, category)),
      box('price-range', 'A$', money('minPrice'), '–', money('maxPrice')),
      checks('delivery', delivery, params.getAll('delivery')), submit('应用筛选'))));
  drawer.inert = !['delivery','maxPriceCents','minPriceCents'].some(key => params.has(key))
    && (!category || roots.some(r => r.id === category));
  const panel = form('filter-form', apply,
    box('filter-line', field('出发地', origin), field('范围', radius), field('排序', sorting),
      h('button', {type:'button', class:'toggle', 'aria-expanded':String(!drawer.inert), onclick(event) {
        drawer.inert = !drawer.inert;
        event.currentTarget.setAttribute('aria-expanded', String(!drawer.inert));
      }}, icon('filter', 17), '更多筛选'),
      params.size > 0 && link('重置', 'market', 'reset')), drawer);
  for (const control of [origin, radius, sorting]) {
    control.onchange = () => {
      if (control === origin && !origin.value) {
        radius.value = '';
        if (sorting.value === 'DISTANCE') sorting.value = '';
      }
      panel.requestSubmit();
    };
  }
  return box('browse-tools', box('categories', tabs.map(t => link(
    [t.code === 'grid' ? icon('grid', 18) : glyph(t.code, 21), t.nameZh],
    marketRoute(params, {category: t.id}), t.id === category ? 'chosen' : ''))), panel);
}

async function market(params) {
  const q = params.get('q');
  const query = new URLSearchParams(params);
  query.delete('source');
  const [page] = await Promise.all([preview ? {items:[]} :
    request((q ? '/search/listings?' : '/listings?') + query), catalog()]);
  const examples = findSamples(params);
  const showExamples = params.get('source') !== 'live';
  const back = params.size ? '?' + params : '';
  const cards = items => box('grid', items.map(item => card(item, back)));
  const category = browseCategories[params.get('category')]?.split(' · ')[0];
  const heading = q ? '“' + q + '” 的搜索结果' : category || '全部商品';
  return box('browse', filters(params),
    box('results', box('actions', h('h1', null, heading),
      !page.items.length && examples.length > 0 && note(examples.length + ' 件演示商品')),
      box('actions', !preview && h('label', {class: 'choice'}, h('input', {type:'checkbox', checked:showExamples,
        onchange: () => go(marketRoute(params, {source: showExamples ? 'live' : ''}))}), '显示演示商品'),
        !preview && button([icon('refresh', 16), '刷新'], render, 'refresh'))),
    page.items.length > 0 && cards(page.items), pager(page, 'market', params),
    examples.length > 0 && [page.items.length > 0 && h('h2', {class:'sample-heading'}, '演示商品 · 仅供浏览'), cards(examples)],
    !examples.length && !page.items.length && box('state', icon('search', 38),
      h('h2', null, '没有匹配的商品'), link('看看全部商品', 'market', 'btn')));
}

async function collection(mine, params) {
  const route = mine ? 'mine' : 'favorites';
  const [page] = await Promise.all([request((mine ? '/listings/mine?' : '/favorites?') + params), catalog()]);
  const status = params.get('status');
  return box('stack', title(mine ? '我发布的商品' : '我的收藏', mine ? 'tag' : 'heart'),
    mine && box('chips', ['', 'DRAFT','AVAILABLE','RESERVED','OFFLINE','SOLD'].map(key =>
      link(states[key] || '全部', key ? route + '?status=' + key : route, (status || '') === key ? primary : 'btn'))),
    page.items.length ? box('grid', page.items.map(item => box('collection-card stack',
      mine || item.status === 'AVAILABLE' ? card(item) : box('state', label(states[item.status]), note('暂时无法查看详情')),
      mine ? link([icon('offer'), '收到的出价'], 'incoming/' + item.listingId, 'btn') :
        button([icon('heart'), '取消收藏'], () => mutate('/favorites/' + item.listingId, 'DELETE'))))) :
      box('state', icon(mine ? 'tag' : 'heart', 36), note(mine ? '暂无对应商品' : '还没有收藏商品'),
        mine ? link([icon('add'), '发布商品'], 'sell', primary) : link('去逛集市', 'market', 'btn')),
    pager(page, route, params));
}

const previewUrls = new Set();

function photoEditor(photos, update) {
  const grid = box('photo-grid');
  const inputFile = input('photo', {required: false, type: 'file', accept: 'image/jpeg,image/png,image/webp', multiple: true});
  const count = note('');
  const addPhoto = h('label', {class:'upload'}, icon('camera', 26), '添加照片', inputFile);
  function draw() {
    count.textContent = photos.length + ' / 9 张';
    addPhoto.hidden = photos.length >= 9;
    fill(grid, photos.map((entry, i) => box('photo-tile', box('photo-tile__img', entry.preview),
      i === 0 && label('封面'), box('actions', i !== 0 && button('设为封面', () => {
        photos.unshift(...photos.splice(i, 1));
        draw();
        update();
      }), button('移除', () => {
        photos.splice(i, 1);
        if (entry.file) {
          URL.revokeObjectURL(entry.preview.src);
          previewUrls.delete(entry.preview.src);
        }
        draw();
        update();
      })))), addPhoto);
  }
  draw();
  inputFile.onchange = () => {
    const files = [...inputFile.files];
    inputFile.value = '';
    if (photos.length + files.length > 9) return toast('最多选择 9 张照片。');
    for (const file of files) {
      const url = URL.createObjectURL(file);
      previewUrls.add(url);
      const preview = h('img', {alt: file.name, src: url});
      photos.push({file, preview, key: crypto.randomUUID()});
    }
    draw();
  };
  inputFile.className = 'visually-hidden';
  return box('photo-editor', grid,
    box('photo-caption', note('支持 JPEG、PNG、WebP'), count));
}

async function sell(id) {
  const [item] = await Promise.all([id && request('/listings/' + id), catalog()]);
  if (item && !item.allowedActions.includes('editListing')) throw new Error('仅可编辑自己的草稿或已下架商品。');
  const photos = (item?.images || []).map(image => ({id: image.photoId, preview: h('img', {src: image.url, alt: ''})}));
  const status = note('第一张照片将作为封面');
  const amount = input('price', {inputMode: 'decimal', required: false, placeholder: '0.00',
    value: item?.priceCents == null ? '' : dollars(item.priceCents)});
  const priceMode = select('priceMode', {NEGOTIABLE: '可议价', FIXED: '一口价', FREE: '免费'}, item?.priceMode);
  priceMode.onchange = () => { amount.disabled = priceMode.value === 'FREE'; };
  priceMode.onchange();
  const optional = name => input(name, {required: false, value: item?.[name] || ''});
  const cbd = Object.keys(suburbs).find(key => suburbs[key].startsWith('Melbourne 3000'));
  const deliveryModes = item?.deliveryModes || ['PUBLIC_MEETUP'];
  const patch = (path, body) => request(path, 'PATCH', body);

  async function save(fields, action) {
    if (preview) return toast('静态预览不会保存或上传数据。');
    const publishing = action === 'publish';
    if (publishing) {
      if (!photos.length || !fields.title.trim() || !fields.description.trim() || !fields.delivery.length ||
          (fields.priceMode !== 'FREE' && !fields.price)) throw new Error('发布前请填写标题、描述、价格，选择交接方式并添加照片。');
      if (['PARTIAL','NOT_WORKING'].includes(fields.functionStatus) && !fields.functionNote.trim()) {
        throw new Error('请补充功能异常的具体情况。');
      }
    }
    draftBody(fields, [], item?.contentVersion);
    const selection = [...photos];
    for (const [i, photo] of selection.entries()) {
      if (photo.id) continue;
      status.textContent = '正在上传照片 ' + (i + 1) + ' / ' + selection.length;
      photo.id = await upload(await compress(photo.file), photo.key);
    }
    status.textContent = '照片已就绪';
    const ids = selection.map(photo => photo.id);
    let result;
    if (publishing) result = await publish(post, fields, ids, item, patch);
    else {
      const body = draftBody(fields, ids, item?.contentVersion);
      result = item ? await patch('/listings/' + id, body) : await post('/listings', body);
    }
    toast(publishing ? '商品已发布' : '已保存');
    go('listing/' + result.listingId);
  }

  const summary = box('sell-preview');
  const editor = form('editor', save, box('stack',
    box('panel', box('photo-heading', sectionHeading('image', '商品照片'), status), photoEditor(photos, update)),
    box('panel', sectionHeading('sheet', '基本信息'),
      field('标题', input('title', {required:false, value:item?.title || '', placeholder:'例如，木质双层书架'})),
      field('商品描述', h('textarea', {class:'input textarea', name:'description', value:item?.description || '',
        placeholder:'介绍尺寸、使用情况或需要留意的地方'})),
      box('row', field('分类', select('categoryId', categories, item?.categoryId)),
        field('所在区域', select('suburbId', suburbs, item?.suburbId || user?.defaultSuburbId || cbd))),
      box('row', field('外观', select('appearance', wear, item?.appearance)),
        field('功能', select('functionStatus', functions, item?.functionStatus))),
      field('功能说明（功能异常时必填）', optional('functionNote')),
      box('row', field('品牌（选填）', optional('brand')), field('型号（选填）', optional('model')))),
    box('panel', sectionHeading('tag', '价格与交接'),
      box('row', field('计价方式', priceMode), field('价格（澳元）', amount)),
      field('原价（澳元，选填）', input('originalPrice', {required:false, inputMode:'decimal',
        value:item?.originalPriceCents == null ? '' : dollars(item.originalPriceCents)})),
      box('stack', '交接方式', checks('delivery', delivery, deliveryModes)))),
    box('panel preview-pane', sectionHeading('eye', '发布预览'), summary,
      note(preview ? '静态预览仅供体验，图片和表单不会上传。' : '发布后展示 30 天，可在到期前续期。' +
        (item ? '文本或价格留空将保留原值。' : '')),
      box('actions', submit(item ? '保存修改' : '保存草稿', {class:'btn', value:'save', disabled:preview}),
        submit([icon('send'), '发布商品'], {value:'publish', disabled:preview}))));
  function update() {
    const fields = new FormData(editor);
    const cost = priceMode.value === 'FREE' ? '免费' : amount.value ? 'A$' + amount.value : '待填写价格';
    const options = fields.getAll('delivery').map(mode => delivery[mode]).join('、');
    const cover = photos.length ? photo({url: photos[0].preview.src}) :
      box('photo empty-cover', icon('image', 36), '添加照片后显示封面');
    fill(summary, cover,
      box('card__body', box('card__title', fields.get('title') || '商品标题'),
        box('card-cost', box('card__price', cost), priceModeLabel(priceMode.value)),
        box('card__meta', icon('location', 14), suburbs[fields.get('suburbId')],
          h('span', null, wear[fields.get('appearance')])),
        options && box('card__meta', icon('trades', 14), options),
        fields.get('description') && h('p', {class:'prose'}, fields.get('description'))));
  }
  editor.oninput = update;
  editor.onchange = update;
  update();
  return box('sell-page stack', title(item ? '编辑商品' : '发布商品'), editor);
}

function management(item) {
  const path = '/listings/' + item.listingId;
  function transition(text, action, warning) {
    return button(text, async () => {
      if (warning && !await ask(text, warning, '确认' + text)) return;
      await mutate(path + '/' + action, 'POST', {expectedReadVersion: item.readVersion});
    });
  }
  const actions = item.allowedActions;
  return box('actions',
    actions.includes('editListing') && [link('编辑商品', 'edit/' + item.listingId, primary),
      transition(item.status === 'DRAFT' ? '发布商品' : '重新发布', 'publish')],
    actions.includes('renew') && transition('续期', 'renew'),
    actions.includes('unpublish') && transition('下架', 'unpublish', '所有未结束的出价将关闭，重新发布后不会恢复。'),
    link([icon('offer'), '收到的出价'], 'incoming/' + item.listingId, 'btn'), link('查看我的交易', 'deals', 'btn'));
}

function proposalFields(value, readOnly) {
  return [field('我的出价（澳元）', input('amount', {inputMode: 'decimal', readOnly, value: dollars(value)})),
    field('留言（选填，最多 200 字）', input('message', {required: false, placeholder: '例如，周末可以面交'})), note(disclosure)];
}

function purchase(item) {
  const action = purchaseAction(item.priceMode);
  const actionIcon = icon(item.priceMode === 'NEGOTIABLE' ? 'offer' : 'trades');
  if (item.sample) return box('sample-info', h('strong', null, icon('info', 17), '演示商品，仅供浏览'),
    note('图片为示意图，商品和卖家均为虚构。此处不接受交易或收藏。'),
    h('button', {class:primary, disabled:true}, actionIcon, action + '（演示）'));
  if (item.sellerId === user?.userId) return management(item);
  if (item.status !== 'AVAILABLE') return link('查看我的交易', 'deals', primary);
  if (!user) return link([actionIcon, '登录后' + action], 'login?next=' + item.listingId, primary);
  const negotiate = item.priceMode === 'NEGOTIABLE';
  return form('panel purchase', async ({amount, message}) => {
    await post('/listings/' + item.listingId + '/offers', offer(item, amount, message));
    toast(negotiate ? '出价已提交' : '申请已提交');
    go('deals');
  }, negotiate ? proposalFields(item.priceCents, false) : [
    input('amount', {type:'hidden', value:dollars(item.priceCents)}),
    field('给卖家留言（选填）', input('message', {required:false, placeholder:'例如，周六上午可以自提'})), note(disclosure)],
  box('actions', submit([actionIcon, action]), button([icon('heart'), '收藏'], async () => {
    await request('/favorites/' + item.listingId, 'PUT');
    toast('已添加到我的收藏');
  }), link('查看收藏', 'favorites')));
}

function gallery(images, name) {
  const hero = photo(images[0], name);
  if (!images.length) return hero;
  const count = h('span', {class:'count'});
  let index = 0;
  const thumbs = box('gallery__thumbs', images.map((image, i) =>
    h('button', {class:'gallery__thumb', 'aria-label':'查看照片 ' + (i + 1), onclick:() => show(i)}, photo(image))));
  function show(i) {
    index = (i + images.length) % images.length;
    fill(hero, h('img', {src: images[index].url, alt:name}));
    count.textContent = (index + 1) + ' / ' + images.length;
    for (const [position, thumb] of [...thumbs.children].entries()) {
      thumb.setAttribute('aria-pressed', String(position === index));
    }
  }
  function expand() {
    const large = () => h('img', {src:images[index].url, alt:name});
    function step(delta) {
      show(index + delta);
      dialog.querySelector('img').replaceWith(large());
    }
    const dialog = h('dialog', {class:'viewer', 'aria-label':'浏览商品图片', onclose:() => dialog.remove(),
      onkeydown(event) {
        if (event.key === 'ArrowLeft') step(-1);
        if (event.key === 'ArrowRight') step(1);
      }}, large(), box('actions', images.length > 1 && [button('上一张', () => step(-1)), button('下一张', () => step(1))],
      button('关闭', () => dialog.close())));
    main.append(dialog);
    dialog.showModal();
  }
  show(0);
  const arrow = (direction, text, delta) => h('button', {type:'button', class:'gallery-arrow ' + direction,
    'aria-label':text, onclick:() => show(index + delta)}, icon(direction, 20));
  return box('gallery', box('gallery-stage',
    h('button', {class:'enlarge', 'aria-label':'放大图片', onclick:expand},
      hero, count, h('span', {class:'magnify'}, icon('expand'))),
    images.length > 1 && [arrow('previous', '上一张照片', -1), arrow('next', '下一张照片', 1)]),
    images.length > 1 && thumbs);
}

async function detail(id, sample, params) {
  const [item] = await Promise.all([sample ? samples.find(s => s.id === id) : request('/listings/' + id), catalog()]);
  if (!item) throw new Error('找不到这件演示商品。');
  const owner = sample ? '校园集市演示账号' : item.sellerId === user?.userId ? '我发布的商品' : '卖家 ' + item.sellerId.slice(-6);
  const name = item.title || '未命名商品';
  const facts = [
    ['location', '所在区域', suburbs[item.suburbId]],
    ['trades', '交接方式', item.deliveryModes?.map(mode => delivery[mode]).join('、')],
    ['eye', '外观', wear[item.appearance]], ['check', '功能', functions[item.functionStatus]],
    ['tag', '品牌', item.brand], ['grid', '型号', item.model]
  ];
  return box('stack', box('crumbs', link([icon('previous', 16), '返回集市'], params.size ? 'market?' + params : 'market'),
    categories[item.categoryId]),
    box('detail', gallery(item.images || [], name), box('detail__right',
      box('head', box('seller', box('seller-icon', icon('user')), owner, label(sample ? '演示' : states[item.status])),
        h('h1', {class:'detail__title'}, name),
        box('detail__price', price(item.priceCents), priceModeLabel(item.priceMode),
          item.originalPriceCents != null && h('del', null, '原价 ' + price(item.originalPriceCents)))),
      h('dl', {class:'facts'}, facts.filter(([,,value]) => value).map(([symbol,key,value]) =>
        h('div', null, h('dt', null, icon(symbol, 17), key), h('dd', null, value)))),
      box('copy', item.description && [sectionHeading('sheet', '商品描述'), h('p', {class:'prose'}, item.description)],
        item.functionNote && note(item.functionNote), item.sellerRisk && note('卖家近期有多次取消记录。')),
      purchase(item), item.expiresAt && item.status === 'AVAILABLE' && note('展示至 ' + time(item.expiresAt)))));
}

function grant(contacts, text, action, selected) {
  if (!contacts.length) return link('先设置联系方式', 'account', primary);
  const choices = Object.fromEntries(contacts.map(c => [c.channel, channels[c.channel] + ' · ' + c.value]));
  return form('stack', async ({channel}) => {
    if (!channel.length) throw new Error('请至少选择一种联系方式。');
    await action(channel);
    await render();
  }, note('买家确认预订后向对方分享以下渠道（可多选）'),
  checks('channel', choices, selected || [contacts[0].channel]), submit(text));
}

const roundNames = {SUBMIT:'首次出价', UPDATE:'更新出价', COUNTER:'还价', AGREE:'同意还价'};

function deadline(iso) {
  const end = Date.parse(iso);
  return box('deadline', icon('clock'), h('time', {dateTime:iso, dataset:{end}}, remaining(end)));
}

function progress(item) {
  const steps = ['PENDING_CONFIRMATION', 'RESERVED', 'PENDING_COMPLETION', 'COMPLETED'];
  const names = ['确认预订', '线下交接', '双方确认', '交易完成'];
  const current = steps.indexOf(item.status);
  if (current < 0) return box('closed', states[item.status], item.endedAt && note(time(item.endedAt)));
  return h('ol', {class:'progress'}, names.map((name, i) => h('li', {
    class:i < current || current === 3 ? 'done' : i === current ? 'now' : '',
    'aria-current':i === current ? 'step' : null
  }, (i < current || current === 3) && icon('check', 16), name)));
}

function timeline(item) {
  return h('details', {open:item.rounds.length > 1}, h('summary', null, '议价记录 · ' + item.currentRound + ' 轮'),
    h('ol', {class:'timeline'}, item.rounds.map(r => h('li', null,
      box('panel__status', h('strong', null, r.actorId === user.userId ? '我' : '对方',
        ' · ', roundNames[r.action], ' ', price(r.amountCents)), note(time(r.occurredAt))),
      note(comparison(item.summary.priceCents, r.amountCents)), r.message && h('p', {class:'prose'}, r.message)))));
}

function offerRow(item, contacts) {
  const path = '/offers/' + item.offerId;
  const last = item.rounds.at(-1);
  const seller = item.sellerId === user.userId;
  const waiting = item.status === 'PENDING_SELLER' || item.status === 'PENDING_BUYER';
  const mine = seller ? item.status === 'PENDING_SELLER' : item.status === 'PENDING_BUYER';
  const actions = item.allowedActions;
  const round = actions.find(a => a === 'UPDATE' || a === 'COUNTER');
  const missing = seller && !contacts.length && mine && !item.frozen;
  const summary = item.summary;
  const canView = seller || item.frozen || summary.listingStatus === 'AVAILABLE';
  let status = states[item.status];
  if (waiting && mine) status = seller ? '请你回应买家出价' : '请你回应卖家还价';
  if (item.frozen) status = '其他买家已获预订，出价暂时冻结，到期时间不变';
  if (item.status === 'CLOSED') status = '商品下架或售出，出价已关闭';
  if (item.status === 'EXPIRED') status = '出价超过有效期';
  return h('article', {class: 'deal'}, box('deal__meta', label(seller ? '收到的出价' : '我的出价'),
    h('strong', null, status), waiting && deadline(item.expiresAt)), box('summary', photo(summary.cover), box('head',
      canView ? link(summary.title, 'listing/' + item.listingId) : h('strong', null, summary.title),
      note('原标价 ' + price(summary.priceCents) + ' · ' + wear[summary.appearance]), box('card-cost', h('strong', {class:'card__price'}, price(last.amountCents)),
        label(comparison(summary.priceCents, last.amountCents))))),
    item.rounds.length === 1 && last.message && h('p', {class: 'prose'}, last.message),
    item.buyerRisk && note('买家近期有多次取消记录。'),
    waiting && note('回应截止 ' + time(item.expiresAt)), timeline(item),
    (actions.includes('accept') || missing) && grant(contacts, '接受出价', channel =>
      post(path + '/accept', accept(item, channel))),
    round && form('stack', (fields, action) => mutate(path + '/rounds', 'POST', roundBody(item, action, fields)),
      proposalFields(last.amountCents, false), box('actions', submit(roundNames[round], {value: round, class:'btn'}),
        actions.includes('AGREE') && submit('同意还价', {value:'AGREE'})),
      actions.includes('AGREE') && note('同意卖家还价 ' + price(last.amountCents) + ' 后，仍需等待卖家选中。')),
    box('actions', actions.includes('reject') && button('拒绝出价', () => mutate(path + '/reject', 'POST', offerVersion(item))),
      actions.includes('withdraw') && button('撤回出价', () => mutate(path + '/withdraw', 'POST', offerVersion(item))),
      item.status === 'ACCEPTED' && link('查看交易进度', 'trades')));
}

function cancelForm(item) {
  const warning = '取消后商品将释放，双方失去本次联系方式访问权。此次主动取消将计入你的近 30 天取消记录。';
  return form('stack', async ({reason}) => {
    if (!reason.trim()) throw new Error('请说明取消原因。');
    if (!await ask('取消交易', warning, '确认取消')) return;
    await mutate('/trades/' + item.tradeId + '/cancel', 'POST', {...complete(item), reason:reason.trim()});
  }, field('取消原因', input('reason', {placeholder:'如无法按约定时间交接'})),
  note(warning), submit('取消交易', {class: 'btn'}));
}

function tradeRow(item, contacts, summary) {
  const path = '/trades/' + item.tradeId;
  const actions = item.allowedActions;
  const visible = ['RESERVED', 'PENDING_COMPLETION', 'COMPLETED'].includes(item.status);
  const details = box('stack');
  const pending = item.status === 'PENDING_CONFIRMATION';
  const completing = item.status === 'PENDING_COMPLETION';
  const canView = visible || pending || item.role === 'SELLER';
  const listing = summary ? 'listing/' + item.listingId : 'trade/' + item.tradeId;
  const name = summary?.title || '交易 ' + item.tradeId.slice(-8);
  return h('article', {class: 'deal'}, box('deal__meta', label(item.role === 'SELLER' ? '卖家' : '买家'),
    h('strong', null, tradeState(item)), pending && deadline(item.reservationDueAt),
      completing && deadline(item.completionDueAt)), progress(item),
    box('summary', summary?.cover && photo(summary.cover), box('head',
      canView || !summary ? link(name, listing) : h('strong', null, name),
      h('strong', null, price(item.amountCents)), link('查看成交出价 · 第 ' + item.acceptedRound + ' 轮', 'offer/' + item.offerId))),
    pending && note('预订确认截止 ' + time(item.reservationDueAt) + '，逾期自动释放。'),
    actions.includes('confirmReservation') && grant(contacts, '确认预订', channel =>
      post(path + '/confirm-reservation', reserve(item, channel))),
    actions.includes('decline') && button('拒绝预订', async () => {
      if (!await ask('拒绝预订', '商品将重新开放，不计入主动取消记录。', '确认拒绝')) return;
      await mutate(path + '/decline', 'POST', complete(item));
    }),
    completing && note('完成确认截止 ' + time(item.completionDueAt) + '。逾期将关闭交易、下架商品并撤销联系权限。'),
    item.status === 'COMPLETED' && note('双方于 ' + time(item.completedAt) + ' 确认完成，联系方式保留 7 天。'),
    visible && button('查看联系方式', async () => {
      fill(details);
      try {
        const values = await request(path + '/contacts');
        fill(details, values.map(c => box('deal__meta', label(channels[c.channel]), h('span', null, c.value))),
          button('隐藏联系方式', () => fill(details)));
      } catch (error) {
        if (error.status !== 404) throw error;
        fill(details, note('联系权限已结束。'));
      }
    }), details,
    actions.includes('replaceGrants') && h('details', null, h('summary', null, '调整分享渠道'),
      grant(contacts, '保存分享渠道', channel => request(path + '/contacts', 'PUT', reserve(item, channel)), item.selectedChannels)),
    actions.includes('complete') && [note(completionWarning(item)), button('确认完成', async () => {
      if (!await ask('确认已线下交接', completionWarning(item), '确认无误')) return;
      await mutate(path + '/confirm-completion', 'POST', complete(item));
    }, primary)],
    actions.includes('cancel') && h('details', {class:'cancel'}, h('summary', null, '取消交易'), cancelForm(item)),
    item.endReason === 'COMPLETION_TIMEOUT' && item.role === 'SELLER' && button('核实后标为已售', async () => {
      const current = await request('/listings/' + item.listingId);
      if (current.status !== 'OFFLINE' || current.contentVersion !== item.listingVersion) throw new Error('原商品已变更，请刷新。');
      if (!await ask('手动标为已售', '请先核实已交接。此操作不可撤销，不会记为双方确认完成。', '标为已售')) return;
      await post('/listings/' + item.listingId + '/mark-sold', {expectedReadVersion: current.readVersion});
      go('listing/' + item.listingId);
    }),
    h('details', null, h('summary', null, '交易进度'),
      item.history.map(step => box('deal__meta', label(states[step.status]), note(time(step.at))))));
}

function dealPage(route, ...rows) {
  const tabs = {deals:'交易概览', trades:'全部交易', outgoing:'我的出价', mine:'按商品看出价'};
  const active = {trade:'trades', incoming:'mine'}[route] || route;
  return box('deals stack', box('panel__status', title('交易中心', 'trades'), button([icon('refresh'), '刷新'], render)),
    box('actions', Object.entries(tabs).map(([key, name]) =>
      h('a', {href:'#' + key, class:'btn', 'aria-current':key === active ? 'page' : null}, name))),
    note('对方操作后，请刷新查看最新进度。'), rows);
}

async function deals() {
  const [contacts, mine, offers, trades] = await Promise.all([
    request('/users/me/contacts'), request('/listings/mine?limit=6'), request('/offers/mine?limit=6'), request('/trades/mine?limit=6')
  ]);
  // Incoming offers are scoped to a listing. Keep the overview bounded; every listing has its own full history.
  const selling = mine.items.filter(item => item.status === 'AVAILABLE' || item.status === 'RESERVED');
  const received = await Promise.all(selling.map(item => request('/listings/' + item.listingId + '/offers?limit=6')));
  const recent = [...received.flatMap(page => page.items), ...offers.items];
  const summaries = new Map(recent.map(bid => [bid.offerId, bid.summary]));
  const bids = recent.filter(item => item.status !== 'ACCEPTED');
  return dealPage('deals', !contacts.length && link('添加联系方式，方便接受出价或确认预订。', 'account'),
    !bids.length && !trades.items.length && box('state', icon('trades', 42), h('h2', null, '暂无近期出价或交易'),
      box('actions', link('去逛集市', 'market', 'btn'), link('去发布', 'sell', primary))),
    trades.items.map(item => tradeRow(item, contacts, summaries.get(item.offerId))),
    bids.map(item => offerRow(item, contacts)),
    mine.items.length > 0 && sectionHeading('tag', '最近发布'),
    mine.items.map(item => box('panel__status', link(item.title || '未命名商品', 'listing/' + item.listingId),
      label(states[item.status]), link([icon('offer'), '收到的出价'], 'incoming/' + item.listingId, 'offer-link'))));
}

async function historyPage(route, id, params) {
  const trade = route === 'trades' || route === 'trade';
  const single = route === 'trade' || route === 'offer';
  const endpoint = route === 'incoming' ? '/listings/' + id + '/offers' :
    (trade ? '/trades/' : '/offers/') + (id || 'mine');
  const [contacts, result] = await Promise.all([request('/users/me/contacts'), request(endpoint + '?' + params)]);
  const page = single ? {items:[result]} : result;
  return dealPage(route, !page.items.length && box('state', icon(trade ? 'trades' : 'offer', 36), note('暂无记录')),
    page.items.map(item => trade ? tradeRow(item, contacts, item.listingAtAcceptance) : offerRow(item, contacts)),
    pager(page, id ? route + '/' + id : route, params));
}

const notices = {
  N01:'收到新出价', N02:'收到对方还价', N03:'对方更新了出价', N04:'买家同意了你的还价，等待你选择',
  N05:'对方拒绝了出价', N06:'买家撤回了出价', N07:'出价已过期', N08:'卖家接受了你的出价',
  RESERVATION_LAST_2H:'预订确认期限提醒', N10:'买家已确认预订', N11:'买家拒绝预订', N12:'预订已超时',
  N13:'对方取消了交易', RESERVED_DAY_3:'交接提醒 · 第 3 天', RESERVED_DAY_7:'交接提醒 · 第 7 天',
  N16:'对方已确认完成', COMPLETION_LAST_24H:'完成确认期限提醒', N18:'双方已确认完成',
  N19:'双方未按时确认，交易已关闭', LISTING_LAST_3D:'商品到期提醒', N21:'商品已到期下架',
  N22:'商品已下架，出价关闭', N23:'商品已售出，出价关闭', N24:'近期主动取消次数较多', N25:'频繁取消提示已解除'
};

async function notifications(params) {
  const query = new URLSearchParams(params);
  const kindFilter = query.get('kind');
  query.delete('kind');
  const page = await request('/notifications?' + query);
  const names = {offer:'报价', trade:'交易', listing:'商品', account:'账号'};
  const current = params.get('unread');
  const category = select('kind', {'':'所有分类', ...names}, kindFilter);
  category.onchange = () => {
    const next = new URLSearchParams(query);
    if (category.value) next.set('kind', category.value);
    go('notifications?' + next);
  };
  const visible = page.items.filter(item => !kindFilter || noticeRoute(item).startsWith(kindFilter + '/')
    || (kindFilter === 'account' && noticeRoute(item) === 'account'));
  const tabs = [[null,'全部消息'],['true','未读'],['false','已读']];
  return box('deals stack', box('panel__status', title('消息中心', 'message'), button([icon('refresh'), '刷新'], render)),
    box('panel__status', box('chips', tabs.map(([key, text]) => link(text, 'notifications' + (key ? '?unread=' + key : ''),
      current === key ? primary : 'btn'))), field('本页分类', category)),
    !visible.length && box('state', icon('message', 34), kindFilter ? '本页暂无该分类消息' : current === 'true' ? '没有未读消息' : '暂无消息'),
    box('inbox', visible.map(item => {
      const route = noticeRoute(item);
      const kind = route.split('/')[0];
      return box('notice' + (item.readAt ? '' : ' unread'), label(names[kind]),
        link([h('strong', null, notices[item.type] || item.summary), note(time(item.createdAt))], route),
        item.readAt ? note('已读') : button([icon('check', 16), '标为已读'], () => mutate('/notifications/' + item.notificationId + '/read', 'PUT')));
    })), pager(page, 'notifications', params));
}

function go(route) {
  if (location.hash === '#' + route) return render();
  location.hash = route;
}

let serial = 0;
async function render() {
  const index = ++serial;
  for (const url of previewUrls) URL.revokeObjectURL(url);
  previewUrls.clear();
  const [path, query] = (location.hash.slice(1) || 'market').split('?');
  const [route, id] = path.split('/');
  const params = new URLSearchParams(query);
  fill(document.querySelector('#search'), searchBar(route === 'market' ? params : new URLSearchParams()));
  const inbox = link([icon('message'), '消息'], 'notifications');
  fill(nav, !preview && [link([icon('trades'), '交易中心'], 'deals'), inbox,
    user ? link([icon('user'), '个人中心'], 'account') : [link('登录', 'login'), link('注册', 'register')]],
    themeButton, link([icon('add'), '发布商品'], 'sell', primary));
  if (user) {
    request('/notifications?unread=true&limit=1').then(page => {
      if (page.items.length) inbox.append(h('span', {class:'unread-dot', 'aria-label':'有未读消息'}));
    }).catch(() => inbox.title = '暂时无法获取未读状态');
  }
  const section = {mine:'account', favorites:'account', trade:'deals', trades:'deals', offer:'deals',
    incoming:'deals', outgoing:'deals', edit:'sell'}[route] || route;
  for (const entry of nav.children) {
    if (entry.hash === '#' + section) entry.setAttribute('aria-current', 'page');
  }
  fill(main, box('state', '加载中…'));
  try {
    let view;
    if (route !== 'sample' && id && !/^[0-9a-f-]{36}$/.test(id)) throw new Error('无效的页面地址。');
    if (route === 'sample') view = await detail(id, true, params);
    else if (preview && route === 'sell') view = await sell();
    else if (preview) view = await market(params);
    else if (!user && !['market','listing'].includes(route)) view = authPage(route === 'register', params.get('next'));
    else if (['account', 'login', 'register'].includes(route)) view = await account();
    else if (route === 'sell' || route === 'edit') view = await sell(id);
    else if (route === 'listing' && id) view = await detail(id, false, params);
    else if (route === 'mine' || route === 'favorites') view = await collection(route === 'mine', params);
    else if (route === 'deals') view = await deals();
    else if (route === 'notifications') view = await notifications(params);
    else if (['incoming','outgoing','trades','trade','offer'].includes(route)) view = await historyPage(route, id, params);
    else view = await market(params);
    if (index !== serial) return;
    fill(main, view);
    main.focus();
    window.scrollTo(0, 0);
  } catch (error) {
    if (index === serial) fill(main, box('state', message(error), button('刷新', render), link('返回集市', 'market')));
  }
}

try {
  if (!preview) await restore();
} catch (error) {
  toast(message(error));
}
setInterval(() => {
  for (const timer of main.querySelectorAll('time[data-end]')) timer.textContent = remaining(Number(timer.dataset.end));
}, 1000);
window.addEventListener('hashchange', render);
render();
