import {h, fill} from '../app/dom.js';
import {glyph} from '../app/art.js';
import {compress, PhotoError} from '../app/photos.js';
import {toast} from '../app/components/toast.js';
import {confirmDialog} from '../app/components/confirm.js';
import {user, restore, login, logout, request, post, upload, saveProfile} from './session.js';
import {dollars, draftBody, publish, offer, accept, reserve, complete, roundBody, offerVersion,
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

const title = text => h('h1', {class: 'page-title'}, text);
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

function authPage(register) {
  return box('auth stack', title(register ? '注册账号' : '登录集市'),
    note('登录邮箱不会自动作为交易联系方式分享。'),
    form('stack', async fields => {
      await login(fields);
      go('account');
    },
    register && field('昵称', input('displayName', {autoComplete: 'nickname'})),
    field('邮箱', input('email', {type: 'email', autoComplete: 'username', placeholder: 'name@example.com'})),
    field('密码', input('password', {type: 'password', autoComplete: register ? 'new-password' : 'current-password'})),
    submit(register ? '注册并登录' : '登录')),
    register ? link('已有账号？登录', 'login') : link('第一次来？注册账号', 'register'));
}

async function account() {
  const [contacts, risk] = await Promise.all([request('/users/me/contacts'), request('/users/me/risk'), catalog()]);
  const saved = Object.fromEntries(contacts.map(c => [c.channel, c.value]));
  const channel = select('channel', channels, contacts[0]?.channel);
  const value = input('value', {value: saved[channel.value] || '', placeholder: '填写联系方式'});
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
  contacts.map(c => box('deal__meta', label(channels[c.channel]), h('span', null, c.value),
    button('移除', async () => {
      if (await ask('移除' + channels[c.channel], '这会隐藏该渠道。有效授权期内重新添加后，对方仍可查看。', '确认移除')) {
        await mutate('/users/me/contacts/' + c.channel, 'DELETE');
      }
    }))),
  field('联系渠道', channel), field('联系方式', value), submit('保存联系方式')),
  form('panel', async fields => {
    if (!fields.defaultSuburbId) delete fields.defaultSuburbId;
    await saveProfile(fields);
    toast('资料已保存');
    await render();
  }, h('h2', null, '个人资料'), field('昵称', input('displayName', {value: user.displayName})),
  field('默认区域', select('defaultSuburbId', user.defaultSuburbId ? suburbs : {'':'未设置', ...suburbs}, user.defaultSuburbId)),
  submit('保存资料')),
  box('panel', h('h2', null, '取消记录'), h('strong', null, '近 30 天主动取消 ' + risk.count30Days + ' 次'),
    note(risk.active ? '当前有频繁取消提示。' : '当前没有频繁取消提示。'),
    note('卖家接受出价后、买家确认预订后，主动取消才计入。拒绝、撤回或超时不计。达到 ' + risk.threshold +
      ' 次时向交易对方提示，降至 ' + (risk.threshold - 1) + ' 次或更少后解除，不影响排序和使用。'),
    risk.nextExpiryAt && note('下一条记录到期时间 ' + time(risk.nextExpiryAt))),
  box('actions', link('我发布的商品', 'mine', 'btn'), link('查看交易', 'deals', 'btn')));
}

let categories, browseCategories, suburbs;
async function catalog() {
  if (categories) return;
  const [groups, areas] = await Promise.all([request('/categories'), request('/suburbs')]);
  const names = groups.map(c => [c.id, c.nameZh + ' · ' + c.nameEn]);
  browseCategories = Object.fromEntries(names);
  categories = Object.fromEntries(names.filter((_, i) => groups[i].parentId));
  suburbs = Object.fromEntries(areas.map(s => [s.id, s.name + ' · ' + s.postcode]));
}

function photo(image, alt = '') {
  return box(alt ? 'photo photo--hero' : 'photo', image ? h('img', {src: image.url, alt}) : glyph('other', 48));
}

function card(item) {
  const where = [suburbs[item.suburbId], wear[item.appearance]].filter(Boolean);
  if (item.distanceMeters != null) where.push('约 ' + (item.distanceMeters / 1000).toFixed(1) + ' km');
  const name = item.title || '未命名商品';
  return h('a', {class: 'card', href: '#listing/' + item.listingId, 'aria-label': name},
    photo(item.cover), item.status !== 'AVAILABLE' && label(states[item.status]),
    box('card__body', box('card__price', price(item.priceCents)),
      box('card__title', name), box('card__meta', where.join(' · '))));
}

async function market(params) {
  const q = params.get('q') || '';
  const [page] = await Promise.all([request((q ? '/search/listings?' : '/listings?') + params), catalog()]);
  const moneyFilter = name => input(name, {inputMode: 'decimal', required: false, placeholder: '不限',
    value: params.has(name + 'Cents') ? dollars(params.get(name + 'Cents')) : ''});
  const filters = box('market-filters',
    field('分类', select('category', {'': '全部分类', ...browseCategories}, params.get('category'))),
    field('出发区域', select('suburb', {'': '不限区域', ...suburbs}, params.get('suburb'))),
    field('距离范围', select('radiusMeters', {'':'不限距离', 2000:'2 km', 5000:'5 km', 10000:'10 km', 30000:'30 km'},
      params.get('radiusMeters') || '')),
    field('排序', select('sort', {'':'默认排序', NEWEST:'最近发布', RELEVANCE:'相关度', PRICE_ASC:'价格从低到高',
      PRICE_DESC:'价格从高到低', DISTANCE:'离我最近'}, params.get('sort'))),
    field('最低价（澳元）', moneyFilter('minPrice')), field('最高价（澳元）', moneyFilter('maxPrice')),
    box('methods', note('交接方式（满足任一即可）'), checks('delivery', delivery, params.getAll('delivery'))));
  const search = form('stack', fields => {
    const query = queryFor(fields);
    return go(query.size ? 'market?' + query : 'market');
  }, box('welcome', box('stack', note('MELBOURNE  /  VIC'), h('h1', null, '逛逛附近的二手好物'),
    h('p', null, '本地出价，约好再见面。'), box('search',
      input('q', {type: 'search', 'aria-label': '搜索商品', placeholder: '用中文或英文搜索商品和分类', required: false, value: q}),
      submit('搜索'))), box('objects', glyph('home', 68), glyph('furniture', 122), glyph('electronics', 96))),
    filters, box('panel__status', note('距离按区域中心估算。'), box('actions',
      params.size > 0 && link('清除筛选', 'market', 'btn'), submit('应用筛选'))));
  return box('stack', search,
    box('panel__status', h('h2', {class: 'section-title'}, q ? '“' + q + '” 的搜索结果' : params.size ? '筛选结果' : '最新上架'),
      button('刷新', render)),
    page.items.length ? box('grid', page.items.map(card)) : box('state', glyph('other', 40),
      h('h2', null, params.size ? '没有匹配的商品' : '还没有在售商品'),
      params.size ? link('看看全部商品', 'market', 'btn') : link('发布第一件商品', 'sell', primary)),
    pager(page, 'market', params));
}

async function collection(mine, params) {
  const route = mine ? 'mine' : 'favorites';
  const [page] = await Promise.all([request((mine ? '/listings/mine?' : '/favorites?') + params), catalog()]);
  const status = params.get('status');
  return box('stack', title(mine ? '我发布的商品' : '我的收藏'),
    mine && box('chips', ['', 'DRAFT','AVAILABLE','RESERVED','OFFLINE','SOLD'].map(key =>
      link(states[key] || '全部', key ? route + '?status=' + key : route, (status || '') === key ? primary : 'btn'))),
    page.items.length ? box('grid', page.items.map(item => box('collection-card stack',
      mine || item.status === 'AVAILABLE' ? card(item) : box('state', label(states[item.status]), note('暂时无法查看详情')),
      mine ? link('收到的出价', 'incoming/' + item.listingId, 'btn') :
        button('取消收藏', () => mutate('/favorites/' + item.listingId, 'DELETE'))))) :
      box('state', note(mine ? '暂无对应商品' : '还没有收藏商品')),
    pager(page, route, params));
}

function photoEditor(photos) {
  const grid = box('photo-grid');
  const inputFile = input('photo', {required: false, type: 'file', accept: 'image/jpeg,image/png,image/webp', multiple: true});
  function draw() {
    fill(grid, photos.map((entry, i) => box('photo-tile', box('photo-tile__img', entry.preview),
      i === 0 && label('封面'), box('actions', i !== 0 && button('设为封面', () => {
        photos.unshift(...photos.splice(i, 1));
        draw();
      }), button('移除', () => {
        photos.splice(i, 1);
        draw();
      })))));
  }
  draw();
  inputFile.onchange = () => {
    const files = [...inputFile.files];
    inputFile.value = '';
    if (photos.length + files.length > 9) return toast('最多选择 9 张照片。');
    for (const file of files) {
      const url = URL.createObjectURL(file);
      const release = () => URL.revokeObjectURL(url);
      const preview = h('img', {alt: file.name, src: url, onload: release, onerror: release});
      photos.push({file, preview, key: crypto.randomUUID()});
    }
    draw();
  };
  return box('stack', field('商品照片（发布时需 1 至 9 张）', inputFile), grid);
}

async function sell(id) {
  const [item] = await Promise.all([id && request('/listings/' + id), catalog()]);
  if (item && !item.allowedActions.includes('editListing')) throw new Error('仅可编辑自己的草稿或已下架商品。');
  const photos = (item?.images || []).map(image => ({id: image.photoId, preview: h('img', {src: image.url, alt: ''})}));
  const status = note('第一张照片将作为封面。');
  const amount = input('price', {inputMode: 'decimal', required: false, placeholder: '0.00',
    value: item?.priceCents == null ? '' : dollars(item.priceCents)});
  const priceMode = select('priceMode', {NEGOTIABLE: '可议价', FIXED: '一口价', FREE: '免费'}, item?.priceMode);
  priceMode.onchange = () => { amount.disabled = priceMode.value === 'FREE'; };
  priceMode.onchange();
  const optional = name => input(name, {required: false, value: item?.[name] || ''});
  const cbd = Object.keys(suburbs).find(key => suburbs[key].startsWith('Melbourne ·'));
  const deliveryModes = item?.deliveryModes || ['PUBLIC_MEETUP'];
  const patch = (path, body) => request(path, 'PATCH', body);

  async function save(fields, action) {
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

  return box('narrow', title(item ? '编辑商品' : '发布商品'), form('stack', save,
    photoEditor(photos), status,
    field('标题', input('title', {required: false, value: item?.title || '', placeholder: '例如，木质双层书架'})),
    field('商品描述', h('textarea', {class: 'input textarea', name: 'description', value: item?.description || '',
      placeholder: '介绍尺寸、使用情况或需要留意的地方'})),
    box('row', field('分类', select('categoryId', categories, item?.categoryId)),
      field('所在区域', select('suburbId', suburbs, item?.suburbId || user.defaultSuburbId || cbd))),
    box('row', field('外观', select('appearance', wear, item?.appearance)),
      field('功能', select('functionStatus', functions, item?.functionStatus))),
    field('功能说明（功能异常时必填）', optional('functionNote')),
    box('row', field('计价方式', priceMode), field('价格（澳元）', amount)),
    box('row', field('品牌（选填）', optional('brand')), field('型号（选填）', optional('model'))),
    field('原价（澳元，选填）', input('originalPrice', {required: false, inputMode: 'decimal',
      value: item?.originalPriceCents == null ? '' : dollars(item.originalPriceCents)})),
    box('stack', '交接方式', checks('delivery', delivery, deliveryModes)),
    note('发布后展示 30 天，可在到期前续期。' + (item ? '文本或价格留空将保留原值。' : '')),
    box('actions', submit(item ? '保存修改' : '保存草稿', {class: 'btn', value: 'save'}),
      submit('发布商品', {value: 'publish'}))));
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
    link('收到的出价', 'incoming/' + item.listingId, 'btn'), link('查看我的交易', 'deals', 'btn'));
}

function proposalFields(value, readOnly) {
  return [field('我的出价（澳元）', input('amount', {inputMode: 'decimal', readOnly, value: dollars(value)})),
    field('留言（选填，最多 200 字）', input('message', {required: false, placeholder: '例如，周末可以面交'})), note(disclosure)];
}

function purchase(item) {
  if (item.sellerId === user?.userId) return management(item);
  if (item.status !== 'AVAILABLE') return link('查看我的交易', 'deals', primary);
  if (!user) return link('登录后出价', 'login', primary);
  return form('panel', async ({amount, message}) => {
    await post('/listings/' + item.listingId + '/offers', offer(item, amount, message));
    toast('出价已提交');
    go('deals');
  }, proposalFields(item.priceCents, item.priceMode !== 'NEGOTIABLE'),
  box('actions', submit('提交出价'), button('收藏', async () => {
    await request('/favorites/' + item.listingId, 'PUT');
    toast('已添加到我的收藏');
  }), link('查看收藏', 'favorites')));
}

async function detail(id) {
  const [item] = await Promise.all([request('/listings/' + id), catalog()]);
  const images = item.images || [];
  const hero = photo(images[0], item.title || '商品照片');
  const thumbs = images.length > 1 && box('gallery__thumbs', images.map((image, i) =>
    h('button', {class: 'gallery__thumb', 'aria-label': '查看照片 ' + (i + 1),
      onclick: () => { hero.querySelector('img').src = image.url; }}, photo(image))));
  return box('stack', box('crumbs', link('← 返回集市', 'market')),
    box('detail', box('gallery', hero, thumbs), box('detail__right',
      box('head', box('actions', label(states[item.status]), note(categories[item.categoryId])),
        h('h1', {class: 'detail__title'}, item.title || '未命名商品'),
        box('detail__price', price(item.priceCents), item.priceMode && label({NEGOTIABLE:'可议价', FREE:'赠送', FIXED:'一口价'}[item.priceMode])),
        item.expiresAt && item.status === 'AVAILABLE' && note('展示至 ' + time(item.expiresAt))),
      box('facts', [suburbs[item.suburbId], item.deliveryModes?.map(mode => delivery[mode]).join('、'),
        wear[item.appearance], functions[item.functionStatus], item.brand, item.model,
        item.originalPriceCents != null && '原价 ' + price(item.originalPriceCents)].filter(Boolean).map(value => h('span', null, value))),
      box('copy', h('p', {class: 'prose'}, item.description), item.functionNote && note(item.functionNote),
        item.sellerRisk && note('卖家近期有多次取消记录。')),
      box('panel', purchase(item)))));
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
  const history = h('details', null, h('summary', null, '议价记录 · ' + item.currentRound + ' 轮'),
    item.rounds.map(r => box('offer-state',
      h('strong', null, r.actorId === user.userId ? '我' : '对方', ' · ', roundNames[r.action], ' ', price(r.amountCents)),
      r.message && h('p', {class:'prose'}, r.message), note(time(r.occurredAt)))));
  return h('article', {class: 'deal'}, box('deal__meta', label(seller ? '收到的出价' : '我的出价'),
    h('span', null, status)), box('summary', photo(summary.cover), box('head',
      canView ? link(summary.title, 'listing/' + item.listingId) : h('strong', null, summary.title),
      note('原标价 ' + price(summary.priceCents) + ' · ' + wear[summary.appearance]), h('strong', null, price(last.amountCents)))),
    last.message && h('p', {class: 'prose'}, last.message),
    item.buyerRisk && note('买家近期有多次取消记录。'),
    waiting && note('回应截止 ' + time(item.expiresAt)), history,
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
  const listing = 'listing/' + item.listingId;
  const name = summary?.title || '交易 ' + item.tradeId.slice(-8);
  return h('article', {class: 'deal'}, box('deal__meta', label(item.role === 'SELLER' ? '卖家' : '买家'),
    h('strong', null, tradeState(item))),
    box('summary', summary?.cover && photo(summary.cover), box('head',
      canView ? link(name, listing) : h('strong', null, name),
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
    actions.includes('cancel') && cancelForm(item),
    item.endReason === 'COMPLETION_TIMEOUT' && item.role === 'SELLER' && button('核实后标为已售', async () => {
      const current = await request('/listings/' + item.listingId);
      if (current.status !== 'OFFLINE' || current.contentVersion !== item.listingVersion) throw new Error('原商品已变更，请刷新。');
      if (!await ask('手动标为已售', '请先核实已交接。此操作不可撤销，不会记为双方确认完成。', '标为已售')) return;
      await post('/listings/' + item.listingId + '/mark-sold', {expectedReadVersion: current.readVersion});
      go(listing);
    }),
    h('details', null, h('summary', null, '交易进度'),
      item.history.map(step => box('deal__meta', label(states[step.status]), note(time(step.at))))));
}

function dealPage(...rows) {
  return box('deals stack', box('panel__status', title('我的交易'), button('刷新', render)),
    box('actions', link('交易概览', 'deals', 'btn'), link('全部交易', 'trades', 'btn'),
      link('我的出价', 'outgoing', 'btn'), link('按商品看出价', 'mine', 'btn')),
    note('对方操作后，请刷新查看最新进度。'), rows);
}

async function deals() {
  const [contacts, mine, offers, trades] = await Promise.all([
    request('/users/me/contacts'), request('/listings/mine?limit=6'), request('/offers/mine?limit=6'), request('/trades/mine?limit=6')
  ]);
  // Incoming offers are scoped to a listing. Keep the overview bounded; every listing has its own full history.
  const selling = mine.items.filter(item => item.status === 'AVAILABLE' || item.status === 'RESERVED');
  const received = await Promise.all(selling.map(item => request('/listings/' + item.listingId + '/offers?limit=6')));
  const bids = [...received.flatMap(page => page.items), ...offers.items].filter(item => item.status !== 'ACCEPTED');
  const summaries = new Map(mine.items.map(item => [item.listingId, item]));
  for (const bid of offers.items) summaries.set(bid.listingId, bid.summary);
  return dealPage(!contacts.length && link('添加联系方式，方便接受出价或确认预订。', 'account'),
    !bids.length && !trades.items.length && box('state', glyph('other', 42), h('h2', null, '暂无近期出价或交易'),
      box('actions', link('去逛集市', 'market', 'btn'), link('去发布', 'sell', primary))),
    trades.items.map(item => tradeRow(item, contacts, summaries.get(item.listingId))),
    bids.map(item => offerRow(item, contacts)),
    mine.items.length > 0 && h('h2', {class: 'section-title'}, '最近发布'),
    mine.items.map(item => box('panel__status', link(item.title || '未命名商品', 'listing/' + item.listingId),
      label(states[item.status]), link('收到的出价', 'incoming/' + item.listingId))));
}

async function historyPage(route, id, params) {
  const trade = route === 'trades' || route === 'trade';
  const single = route === 'trade' || route === 'offer';
  const endpoint = route === 'incoming' ? '/listings/' + id + '/offers' :
    (trade ? '/trades/' : '/offers/') + (id || 'mine');
  const [contacts, result] = await Promise.all([request('/users/me/contacts'), request(endpoint + '?' + params)]);
  const page = single ? {items:[result]} : result;
  return dealPage(!page.items.length && note('暂无记录'),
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
  const page = await request('/notifications?' + params);
  return box('deals stack', box('panel__status', title('通知'), button('刷新', render)),
    box('actions', link('全部通知', 'notifications', 'btn'), link('未读', 'notifications?unread=true', 'btn'),
      link('已读', 'notifications?unread=false', 'btn')),
    !page.items.length && box('state', '暂无通知'),
    page.items.map(item => box('deal', box('panel__status', link(notices[item.type] || item.summary, noticeRoute(item)),
      item.readAt ? label('已读') : button('标为已读', () => mutate('/notifications/' + item.notificationId + '/read', 'PUT'))),
      note(time(item.createdAt)))), pager(page, 'notifications', params));
}

function go(route) {
  if (location.hash === '#' + route) return render();
  location.hash = route;
}

let serial = 0;
async function render() {
  const index = ++serial;
  const [path, query] = (location.hash.slice(1) || 'market').split('?');
  const [route, id] = path.split('/');
  const params = new URLSearchParams(query);
  fill(nav, link('逛集市', 'market'), link('我的交易', 'deals'),
    user ? [link('我发布的', 'mine'), link('收藏', 'favorites'), link('通知', 'notifications'), link('我的账号', 'account')]
      : [link('登录', 'login'), link('注册', 'register')], link('发布商品', 'sell', primary));
  for (const entry of nav.children) {
    if (entry.hash === '#' + route) entry.setAttribute('aria-current', 'page');
  }
  fill(main, box('state', '加载中…'));
  try {
    let view;
    if (id && !/^[0-9a-f-]{36}$/.test(id)) throw new Error('无效的页面地址。');
    if (!user && !['market','listing'].includes(route)) view = authPage(route === 'register');
    else if (['account', 'login', 'register'].includes(route)) view = await account();
    else if (route === 'sell' || route === 'edit') view = await sell(id);
    else if (route === 'listing' && id) view = await detail(id);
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
  await restore();
} catch (error) {
  toast(message(error));
}
window.addEventListener('hashchange', render);
render();
