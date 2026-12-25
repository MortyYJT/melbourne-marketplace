import {h, fill} from '../app/dom.js';
import {glyph} from '../app/art.js';
import {compress, PhotoError} from '../app/photos.js';
import {toast} from '../app/components/toast.js';
import {user, restore, login, logout, request, post, upload} from './session.js';
import {cents, dollars, publish, offer, accept, reserve, complete} from './market.js';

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
const price = value => value === 0 ? '免费' : 'A$' + dollars(value);
const box = (style, ...children) => h('div', {class: style}, children);
const link = (text, route, style) => h('a', {href: '#' + route, class: style}, text);
const field = (text, control) => h('label', {class: 'field'}, text, control);
const input = (name, attrs) => h('input', {name, class: 'input', required: true, ...attrs});
const submit = text => h('button', {type: 'submit', class: primary}, text);
const title = text => h('h1', {class: 'page-title'}, text);
const label = text => h('span', {class: 'badge'}, text);
const note = text => h('p', {class: 'muted'}, text);

function select(name, options, current) {
  return h('select', {name, class: 'select', required: true}, Object.entries(options).map(
    ([value, text]) => h('option', {value, selected: value === current}, text)));
}

function message(error) {
  if (error instanceof PhotoError) return '无法处理照片，请换一张 JPEG、PNG 或 WebP 图片。';
  if (error instanceof TypeError) return '连接失败，请检查本地服务后重试。';
  const codes = {
    ACCOUNT_CONFLICT: '该邮箱已注册，请登录。', ACTIVE_OFFER_EXISTS: '你已出过价，请到“我的交易”查看。',
    LISTING_OCCUPIED: '商品已被预订。', STALE_VERSION: '状态已更新，请刷新后再操作。',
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
  button.disabled = true;
  button.setAttribute('aria-busy', 'true');
  try {
    await action();
  } catch (error) {
    if (error.draftId) go('listing/' + error.draftId);
    toast(message(error));
  } finally {
    busy = false;
    button.disabled = false;
    button.removeAttribute('aria-busy');
  }
}

function button(text, action, style = 'btn') {
  return h('button', {type: 'button', class: style, onclick: event => run(event.currentTarget, action)}, text);
}

function form(style, action, ...fields) {
  return h('form', {class: style, onsubmit(event) {
    event.preventDefault();
    const data = Object.fromEntries(new FormData(event.target));
    run(event.submitter || event.target.querySelector('[type=submit]'), () => action(data));
  }}, fields);
}

function authPage(register) {
  return box('auth stack', title(register ? '注册账号' : '登录集市'),
    note('本地演示请使用测试邮箱和独立密码。'),
    form('stack', async fields => {
      await login(fields);
      go('account');
    },
    register && field('昵称', input('displayName', {autoComplete: 'nickname'})),
    field('邮箱', input('email', {type: 'email', autoComplete: 'username', placeholder: 'name@example.test'})),
    field('密码', input('password', {type: 'password', autoComplete: register ? 'new-password' : 'current-password'})),
    submit(register ? '注册并登录' : '登录')),
    register ? link('已有账号？登录', 'login') : link('第一次来？注册账号', 'register'));
}

async function account() {
  const contacts = await request('/users/me/contacts');
  const saved = Object.fromEntries(contacts.map(c => [c.channel, c.value]));
  const channel = select('channel', channels, contacts[0]?.channel);
  const value = input('value', {value: saved[channel.value] || '', placeholder: '填写测试联系方式'});
  channel.onchange = () => { value.value = saved[channel.value] || ''; };
  return box('auth stack', box('panel__status', title(user.displayName), button('退出登录', async () => {
    await logout();
    go('market');
  })), note(user.email),
  form('panel', async ({channel, value}) => {
    await request('/users/me/contacts/' + channel, 'PUT', {value});
    toast('联系方式已保存');
    await render();
  }, h('h2', null, '联系方式'), note('交易前至少保存一种。确认预订后，双方才能查看彼此选择分享的联系方式。'),
  contacts.map(c => box('deal__meta', label(channels[c.channel]), h('span', null, c.value))),
  field('联系渠道', channel), field('联系方式', value), submit('保存联系方式')),
  box('actions', link('去逛集市', 'market', 'btn'), link('去发布', 'sell', 'btn'), link('查看交易', 'deals', 'btn')));
}

let categories, suburbs;
async function catalog() {
  if (categories) return;
  const [groups, areas] = await Promise.all([request('/categories'), request('/suburbs')]);
  categories = Object.fromEntries(groups.filter(c => c.parentId).map(c => [c.id, c.nameZh]));
  suburbs = Object.fromEntries(areas.map(s => [s.id, s.name + ' · ' + s.postcode]));
}

function photo(image, alt = '') {
  return box(alt ? 'photo photo--hero' : 'photo', image ? h('img', {src: image.url, alt}) : glyph('other', 48));
}

function card(item) {
  return h('a', {class: 'card', href: '#listing/' + item.listingId, 'aria-label': item.title},
    photo(item.cover), box('card__body', box('card__price', price(item.priceCents)),
      box('card__title', item.title), box('card__meta', suburbs[item.suburbId], ' · ', wear[item.appearance])));
}

async function market(params) {
  const q = params.get('q') || '';
  const query = new URLSearchParams();
  if (q) query.set('q', q);
  if (params.get('cursor')) query.set('cursor', params.get('cursor'));
  const [page] = await Promise.all([request((q ? '/search/listings?' : '/listings?') + query), catalog()]);
  const search = form('search', ({q}) => go(q.trim() ? 'market?' + new URLSearchParams({q: q.trim()}) : 'market'),
    input('q', {type: 'search', 'aria-label': '搜索商品', placeholder: '搜索商品、品牌或关键词', required: false, value: q}),
    submit('搜索'));
  return box('stack', box('welcome', box('stack', note('MELBOURNE  /  VIC'), h('h1', null, '逛逛附近的二手好物'),
    h('p', null, '本地出价，约好再见面。'), search),
    box('objects', glyph('home', 68), glyph('furniture', 122), glyph('electronics', 96))),
  box('panel__status', h('h2', {class: 'section-title'}, q ? '“' + q + '” 的搜索结果' : '最新上架'),
    q ? link('清除搜索', 'market') : button('刷新', render)),
  page.items.length ? box('grid', page.items.map(card)) : box('state', glyph('other', 40),
    h('h2', null, q ? '没有匹配的商品' : '还没有在售商品'),
    q ? link('看看全部商品', 'market', 'btn') : link('发布第一件商品', 'sell', primary)),
  page.nextCursor && box('pager', link('下一页', 'market?' + new URLSearchParams({q, cursor: page.nextCursor}), 'btn')));
}

async function sell() {
  await catalog();
  const preview = box('photo-grid');
  const fileInput = input('photo', {type: 'file', accept: 'image/jpeg,image/png,image/webp', multiple: true});
  let selection;
  fileInput.onchange = () => {
    const files = [...fileInput.files];
    fill(preview);
    selection = files.map(file => ({file, key: crypto.randomUUID()}));
    fileInput.setCustomValidity(files.length > 9 ? '最多选择 9 张照片。' : '');
    if (files.length > 9) return fileInput.reportValidity();
    for (const {file} of selection) {
      const url = URL.createObjectURL(file);
      const release = () => URL.revokeObjectURL(url);
      preview.append(box('photo-tile__img', h('img', {alt: file.name, src: url, onload: release, onerror: release})));
    }
  };
  const working = Object.fromEntries(Object.entries(functions).filter(([key]) => !['PARTIAL', 'NOT_WORKING'].includes(key)));
  const cbd = Object.keys(suburbs).find(id => suburbs[id].startsWith('Melbourne ·'));
  const status = note('第一张照片将作为封面。');
  return box('narrow', title('发布商品'), form('stack', async fields => {
    cents(fields.price);
    const photos = selection;
    for (const [i, photo] of photos.entries()) {
      status.textContent = '正在上传照片 ' + (i + 1) + ' / ' + photos.length;
      if (!photo.id) photo.id = await upload(await compress(photo.file), photo.key);
    }
    status.textContent = '照片已上传';
    const result = await publish(post, fields, photos.map(photo => photo.id));
    toast('商品已发布');
    go('listing/' + result.listingId);
  }, field('商品照片（1 至 9 张）', fileInput), status, preview,
  field('标题', input('title', {placeholder: '例如，木质双层书架'})),
  field('商品描述', h('textarea', {class: 'input textarea', name: 'description', required: true, placeholder: '介绍尺寸、使用情况或需要留意的地方'})),
  box('row', field('分类', select('categoryId', categories)), field('所在区域', select('suburbId', suburbs, cbd))),
  box('row', field('外观', select('appearance', wear)), field('功能', select('functionStatus', working))),
  box('row', field('价格（澳元）', input('price', {inputMode: 'decimal', placeholder: '0.00'})),
    field('交接方式', select('delivery', delivery))),
  note('标价可议，填 0 表示免费赠送。'), submit('发布商品')));
}

function purchase(item) {
  if (item.sellerId === user?.userId && item.status === 'DRAFT') {
    return button('重新发布', async () => {
      await post('/listings/' + item.listingId + '/publish', {expectedReadVersion: item.readVersion});
      await render();
    }, primary);
  }
  if (item.sellerId === user?.userId || item.status !== 'AVAILABLE') return link('查看我的交易', 'deals', primary);
  if (!user) return link('登录后出价', 'login', primary);
  return form('panel', async ({amount, message}) => {
    await post('/listings/' + item.listingId + '/offers', offer(item, amount, message));
    toast('出价已提交');
    go('deals');
  }, field('我的出价（澳元）', input('amount', {
    inputMode: 'decimal', readOnly: item.priceMode !== 'NEGOTIABLE', value: dollars(item.priceCents)
  })), field('留言（选填）', input('message', {required: false, maxLength: 200, placeholder: '例如，周末可以面交'})),
  submit('提交出价'));
}

async function detail(id) {
  const [item] = await Promise.all([request('/listings/' + id), catalog()]);
  const images = item.images || [];
  const hero = photo(images[0], item.title);
  const thumbs = images.length > 1 && box('gallery__thumbs', images.map((image, i) =>
    h('button', {class: 'gallery__thumb', 'aria-label': '查看照片 ' + (i + 1),
      onclick: () => { hero.querySelector('img').src = image.url; }}, photo(image))));
  return box('stack', box('crumbs', link('← 返回集市', 'market')),
    box('detail', box('gallery', hero, thumbs), box('detail__right',
      box('head', box('actions', label(states[item.status]), note(categories[item.categoryId])),
        h('h1', {class: 'detail__title'}, item.title),
        box('detail__price', price(item.priceCents), item.priceMode === 'NEGOTIABLE' && label('可议价'))),
      box('facts', [suburbs[item.suburbId], item.deliveryModes.map(mode => delivery[mode]).join('、'),
        wear[item.appearance], functions[item.functionStatus]].map(value => h('span', null, value))),
      box('copy', h('p', {class: 'prose'}, item.description), item.functionNote && note(item.functionNote),
        item.sellerRisk && note('卖家近期有多次取消记录。')),
      box('panel', purchase(item)))));
}

function grant(contacts, text, action) {
  if (!contacts.length) return link('先设置联系方式', 'account', primary);
  const choices = Object.fromEntries(contacts.map(c => [c.channel, channels[c.channel] + ' · ' + c.value]));
  return form('stack', async ({channel}) => {
    await action(channel);
    await render();
  }, field('预订后向对方分享', select('channel', choices)), submit(text));
}

function offerRow(item, contacts) {
  const last = item.rounds.at(-1);
  const seller = item.sellerId === user.userId;
  const canAccept = item.allowedActions.includes('accept');
  const missing = seller && !contacts.length && item.status === 'PENDING_SELLER' && !item.frozen;
  return h('article', {class: 'deal'}, box('deal__meta', label(seller ? '收到的出价' : '我的出价'),
    h('span', null, item.frozen ? '商品已被预订' : states[item.status])),
  box('summary', photo(item.summary.cover), box('head', h('strong', null, item.summary.title), price(last.amountCents))),
  last.message && h('p', {class: 'prose'}, last.message),
  item.buyerRisk && note('买家近期有多次取消记录。'),
  (canAccept || missing) && grant(contacts, '接受出价', channel =>
    post('/offers/' + item.offerId + '/accept', accept(item, channel))));
}

function tradeRow(item, contacts, summary) {
  const path = '/trades/' + item.tradeId;
  const visible = ['RESERVED', 'PENDING_COMPLETION', 'COMPLETED'].includes(item.status);
  const details = box('stack');
  const status = states[item.status];
  return h('article', {class: 'deal'}, box('deal__meta', label(item.role === 'SELLER' ? '我卖出的' : '我买入的'),
    h('strong', null, status)),
  box('summary', summary?.cover && photo(summary.cover), box('head',
    h('strong', null, summary?.title || '交易 ' + item.tradeId.slice(-8)), price(item.amountCents))),
  item.allowedActions.includes('confirmReservation') && grant(contacts, '确认预订', channel =>
    post(path + '/confirm-reservation', reserve(item, channel))),
  item.status === 'PENDING_CONFIRMATION' && note('预订确认截止时间 ' + new Date(item.reservationDueAt).toLocaleString('zh-CN')),
  item.allowedActions.includes('complete') && note('请在双方线下交接后确认。'),
  box('actions', visible && button('查看联系方式', async () => {
    const values = await request(path + '/contacts');
    fill(details, values.map(c => box('deal__meta', label(channels[c.channel]), h('span', null, c.value))));
  }), item.allowedActions.includes('complete') && button('确认完成', async () => {
    await post(path + '/confirm-completion', complete(item));
    await render();
  }, primary)), details);
}

async function deals() {
  const [contacts, mine, offers, trades] = await Promise.all([
    request('/users/me/contacts'), request('/listings/mine'), request('/offers/mine'), request('/trades/mine')
  ]);
  // /offers/mine only contains the buyer's own offers. Sellers read incoming bids per listing.
  const selling = mine.items.filter(item => item.status === 'AVAILABLE');
  const received = await Promise.all(selling.map(item => request('/listings/' + item.listingId + '/offers')));
  const bids = [...received.flatMap(page => page.items), ...offers.items].filter(item => item.status !== 'ACCEPTED');
  const summaries = new Map(mine.items.map(item => [item.listingId, item]));
  for (const bid of offers.items) summaries.set(bid.listingId, bid.summary);
  return box('deals stack', box('panel__status', title('我的交易'), button('刷新', render)),
    note('对方操作后，请刷新查看最新进度。'),
    !contacts.length && link('添加联系方式，方便接受出价或确认预订。', 'account'),
    !bids.length && !trades.items.length && box('state', glyph('other', 42), h('h2', null, '暂无出价或交易'),
      box('actions', link('去逛集市', 'market', 'btn'), link('去发布', 'sell', primary))),
    trades.items.map(item => tradeRow(item, contacts, summaries.get(item.listingId))),
    bids.map(item => offerRow(item, contacts)),
    mine.items.length > 0 && h('h2', {class: 'section-title'}, '我发布的商品'),
    mine.items.map(item => box('panel__status', link(item.title || '未命名商品', 'listing/' + item.listingId), label(states[item.status]))));
}

function go(route) {
  if (location.hash === '#' + route) return render();
  location.hash = route;
}

let serial = 0;
async function render() {
  const index = ++serial;
  const [route, query] = (location.hash.slice(1) || 'market').split('?');
  fill(nav, link('逛集市', 'market'), link('我的交易', 'deals'),
    user ? link('我的账号', 'account') : [link('登录', 'login'), link('注册', 'register')],
    link('发布商品', 'sell', primary));
  for (const entry of nav.children) {
    if (entry.hash === '#' + route) entry.setAttribute('aria-current', 'page');
  }
  fill(main, box('state', '加载中…'));
  try {
    let view;
    if (!user && ['sell', 'deals', 'login', 'account', 'register'].includes(route)) view = authPage(route === 'register');
    else if (['account', 'login', 'register'].includes(route)) view = await account();
    else if (route === 'sell') view = await sell();
    else if (route === 'deals') view = await deals();
    else if (/^listing\/[0-9a-f-]{36}$/.test(route)) view = await detail(route.slice(8));
    else view = await market(new URLSearchParams(query));
    if (index !== serial) return;
    fill(main, view);
    main.focus();
    window.scrollTo(0, 0);
  } catch (error) {
    if (index === serial) fill(main, box('state', message(error), button('刷新', render)));
  }
}

try {
  await restore();
} catch (error) {
  toast(message(error));
}
window.addEventListener('hashchange', render);
render();
