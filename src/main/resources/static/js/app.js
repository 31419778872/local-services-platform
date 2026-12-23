/* 禾集优选 · 农产品团购前端（原生 JS 单页应用，hash 路由） */
(function () {
  'use strict';

  var $app = document.getElementById('app');
  var $nav = document.getElementById('nav');
  var $modalRoot = document.getElementById('modal-root');
  var $toastRoot = document.getElementById('toast-root');

  var state = {
    user: null,             // {id, nickName, icon}
    types: [],              // 分类列表
    shopCache: {},          // shopId -> Shop
    voucherCache: {},       // shopId -> [Voucher]
    seckillAll: null,       // 全站秒杀券聚合缓存
    hotBlogs: undefined,    // 热门食记缓存
    home: { typeId: null, kw: '', page: 1, list: [], loading: false, noMore: false }
  };

  /* ================= 工具 ================= */
  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }
  function pad(n) { return n < 10 ? '0' + n : '' + n; }
  function fmtPrice(fen) {
    var n = Number(fen || 0) / 100;
    var s = Number.isInteger(n) ? String(n) : n.toFixed(2).replace(/0$/, '');
    return '¥' + s;
  }
  function imgList(images) {
    return String(images || '').split(',').map(function (x) { return x.trim(); }).filter(Boolean);
  }
  function firstImage(images) {
    return imgList(images)[0] || '/images/farm/farm-1.svg';
  }
  function fmtRules(rules) {
    return String(rules || '').split(/\\n|\n/).map(function (x) { return x.trim(); }).filter(Boolean);
  }
  function fmtDateTime(ts) {
    var d = new Date(ts);
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) + ' '
      + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
  }
  function toast(msg, type, duration) {
    var div = document.createElement('div');
    div.className = 'toast ' + (type || 'info');
    div.textContent = msg;
    $toastRoot.appendChild(div);
    requestAnimationFrame(function () { div.classList.add('show'); });
    setTimeout(function () {
      div.classList.remove('show');
      setTimeout(function () { div.remove(); }, 300);
    }, duration || 2400);
  }
  function emptyBlock(text) {
    return '<div class="empty"><div class="empty-icon">🌱</div><div>' + esc(text) + '</div></div>';
  }
  function errorBlock(text) {
    return '<div class="empty error"><div class="empty-icon">⚠️</div><div>' + esc(text) + '</div></div>';
  }
  function imgFallback(img) {
    img.onerror = null;
    img.src = '/images/farm/farm-1.svg';
  }

  /* ================= 导航 ================= */
  function renderNav() {
    var h = location.hash || '#/';
    var isHome = h === '#/' || h === '#' || h.indexOf('#/shop/') === 0;
    var userHtml;
    if (state.user) {
      var nick = state.user.nickName || '农友';
      userHtml = '<span class="user-chip"><span class="avatar">' + esc(nick.charAt(0)) + '</span>'
        + '<span class="user-name">' + esc(nick) + '</span></span>'
        + '<button class="btn btn-ghost" onclick="App.logout()">退出</button>';
    } else {
      userHtml = '<button class="btn btn-primary" onclick="App.openLogin()">登录 / 注册</button>';
    }
    $nav.innerHTML = ''
      + '<a class="nav-logo" href="#/"><span class="logo-mark">🌾</span><span>禾集优选<small>农产品团购平台</small></span></a>'
      + '<nav class="nav-links">'
      + '  <a href="#/" class="' + (isHome ? 'active' : '') + '">首页</a>'
      + '  <a href="#/seckill" class="' + (h === '#/seckill' ? 'active' : '') + '">限时秒杀</a>'
      + '  <a href="#/orders" class="' + (h === '#/orders' ? 'active' : '') + '">我的订单</a>'
      + '</nav>'
      + '<div class="nav-user">' + userHtml + '</div>';
  }

  /* ================= 路由 ================= */
  function router() {
    var hash = location.hash || '#/';
    window.scrollTo(0, 0);
    renderNav();
    if (hash === '#/' || hash === '#') { renderHome(); return; }
    if (hash.indexOf('#/shop/') === 0) {
      var id = Number(hash.split('/')[2]);
      if (id) { renderShop(id); return; }
    }
    if (hash === '#/seckill') { renderSeckill(); return; }
    if (hash === '#/orders') { renderOrders(); return; }
    location.hash = '#/';
  }

  /* ================= 首页 ================= */
  function renderHome() {
    var h = state.home;
    var listTitle = h.typeId ? '分类农场' : (h.kw ? '搜索结果' : '热门农场');
    $app.innerHTML = ''
      + '<section class="hero">'
      + '  <div class="hero-inner">'
      + '    <div class="hero-tag">🌱 产地直供 · 新鲜到家</div>'
      + '    <h1>从田间到餐桌，<span>好农货直达你家</span></h1>'
      + '    <p>严选本地生态农场与合作社，团购直采省去中间环节，限时秒杀天天有惊喜</p>'
      + '    <div class="hero-search">'
      + '      <input id="home-search" type="text" placeholder="搜索农场名称，例如：蔬菜、果园、土鸡" value="' + esc(h.kw) + '">'
      + '      <button class="btn btn-orange" onclick="App.doSearch()">搜索</button>'
      + '    </div>'
      + (h.kw ? '<div class="search-tip">当前搜索「' + esc(h.kw) + '」 <a href="javascript:void(0)" onclick="App.clearSearch()">清除</a></div>' : '')
      + '  </div>'
      + '</section>'
      + '<section class="section">'
      + '  <div class="section-head"><h2>农产品分类</h2>' + (h.typeId ? '<a href="javascript:void(0)" class="more" onclick="App.clearType()">查看全部 →</a>' : '') + '</div>'
      + '  <div class="cat-grid" id="cat-grid"><div class="loading-inline">加载中...</div></div>'
      + '</section>'
      + '<section class="section">'
      + '  <div class="section-head"><h2>⚡ 限时秒杀</h2><a href="#/seckill" class="more">全部秒杀 →</a></div>'
      + '  <div class="seckill-strip" id="seckill-strip"><div class="loading-inline">加载中...</div></div>'
      + '</section>'
      + '<section class="section">'
      + '  <div class="section-head"><h2>' + listTitle + '</h2></div>'
      + '  <div class="shop-grid" id="shop-list"></div>'
      + '  <div class="load-more" id="load-more"></div>'
      + '</section>'
      + '<section class="section">'
      + '  <div class="section-head"><h2>🍽 农场食记</h2></div>'
      + '  <div class="blog-grid" id="blog-list"><div class="loading-inline">加载中...</div></div>'
      + '</section>';
    var input = document.getElementById('home-search');
    if (input) {
      input.addEventListener('keydown', function (e) { if (e.key === 'Enter') doSearch(); });
    }
    loadTypes();
    loadSeckillStrip();
    loadHotBlogs();
    reloadShops();
  }

  async function loadTypes() {
    var box = document.getElementById('cat-grid');
    if (!box) return;
    try {
      if (!state.types.length) state.types = (await api.getTypes()) || [];
      box.innerHTML = state.types.map(function (t) {
        var iconHtml = String(t.icon || '🌿').charAt(0) === '/'
          ? '<img class="cat-icon-img" src="' + esc(t.icon) + '" onerror="App.imgFallback(this)" alt="">'
          : '<span class="cat-icon">' + esc(t.icon || '🌿') + '</span>';
        return '<button class="cat-item' + (state.home.typeId === t.id ? ' active' : '') + '" onclick="App.pickType(' + t.id + ')">'
          + iconHtml + '<span class="cat-name">' + esc(t.name) + '</span></button>';
      }).join('');
    } catch (e) {
      box.innerHTML = errorBlock(e.message);
    }
  }

  async function loadSeckillStrip() {
    var box = document.getElementById('seckill-strip');
    if (!box) return;
    try {
      var list = await getAllSeckillVouchers(false);
      if (!list.length) { box.innerHTML = emptyBlock('暂无秒杀活动'); return; }
      box.innerHTML = list.slice(0, 4).map(function (v) { return seckillCard(v); }).join('');
    } catch (e) {
      box.innerHTML = errorBlock(e.message);
    }
  }

  async function loadHotBlogs() {
    var box = document.getElementById('blog-list');
    if (!box) return;
    try {
      if (state.hotBlogs === undefined) {
        state.hotBlogs = (await api.getHotBlogs(1)) || [];
      }
      if (!state.hotBlogs.length) { box.innerHTML = emptyBlock('还没有农场食记'); return; }
      box.innerHTML = state.hotBlogs.map(blogCard).join('');
    } catch (e) {
      box.innerHTML = errorBlock(e.message);
    }
  }

  function shopCard(s) {
    return '<a class="shop-card" href="#/shop/' + s.id + '">'
      + '<div class="shop-img"><img src="' + esc(firstImage(s.images)) + '" onerror="App.imgFallback(this)" alt="' + esc(s.name) + '"></div>'
      + '<div class="shop-info">'
      + '  <div class="shop-name">' + esc(s.name) + '</div>'
      + '  <div class="shop-meta"><span class="score">★ ' + (Number(s.score || 0) / 10).toFixed(1) + '</span><span>已售 ' + (s.sold || 0) + '</span><span>' + esc(s.area || '') + '</span></div>'
      + '  <div class="shop-addr">📍 ' + esc(s.address || '') + '</div>'
      + '  <div class="shop-foot"><span class="avg">人均 ' + fmtPrice(Number(s.avgPrice || 0) * 100) + '</span><span class="go">查看团购 →</span></div>'
      + '</div></a>';
  }

  async function reloadShops() {
    var h = state.home;
    h.page = 1; h.noMore = false; h.list = []; h.loading = false;
    var box = document.getElementById('shop-list');
    if (box) box.innerHTML = '<div class="page-loading">正在加载农场...</div>';
    await loadShopPage();
  }

  async function loadShopPage() {
    var h = state.home;
    if (h.loading || h.noMore) return;
    h.loading = true;
    var box = document.getElementById('shop-list');
    var more = document.getElementById('load-more');
    if (more) more.innerHTML = '<span class="loading-inline">加载中...</span>';
    try {
      var records;
      if (h.typeId) {
        records = await api.getShopsByType(h.typeId, h.page);
        h.noMore = !records || records.length < 5;
      } else {
        records = await api.getShopsByName(h.kw, h.page);
        h.noMore = !records || records.length < 10;
      }
      records = records || [];
      h.page += 1;
      h.list = h.list.concat(records);
      records.forEach(function (s) { state.shopCache[s.id] = s; });
      if (box) {
        box.innerHTML = h.list.length ? h.list.map(shopCard).join('') : emptyBlock('没有找到相关的农场，换个关键词试试～');
      }
      if (more) {
        if (!h.list.length) more.innerHTML = '';
        else if (!h.noMore) more.innerHTML = '<button class="btn btn-outline" onclick="App.loadMore()">加载更多农场</button>';
        else more.innerHTML = '<span class="muted">— 已经到底啦 —</span>';
      }
    } catch (e) {
      if (box && !h.list.length) box.innerHTML = errorBlock(e.message);
      if (more) more.innerHTML = '';
    } finally {
      h.loading = false;
    }
  }

  function doSearch() {
    var input = document.getElementById('home-search');
    if (!input) return;
    state.home.kw = input.value.trim();
    state.home.typeId = null;
    renderHome();
  }
  function clearSearch() { state.home.kw = ''; renderHome(); }
  function clearType() { state.home.typeId = null; renderHome(); }
  function pickType(id) {
    state.home.typeId = state.home.typeId === id ? null : id;
    state.home.kw = '';
    renderHome();
  }
  function loadMore() { loadShopPage(); }

  /* ================= 秒杀券聚合 ================= */
  async function getAllShops() {
    var all = [], page = 1;
    while (page <= 5) {
      var records = (await api.getShopsByName('', page)) || [];
      records.forEach(function (s) { state.shopCache[s.id] = s; });
      all = all.concat(records);
      if (records.length < 10) break;
      page += 1;
    }
    return all;
  }

  async function getShopVouchers(shopId) {
    if (state.voucherCache[shopId]) return state.voucherCache[shopId];
    var list = (await api.getVouchers(shopId)) || [];
    state.voucherCache[shopId] = list;
    return list;
  }

  var seckillPromise = null;
  function getAllSeckillVouchers(force) {
    if (state.seckillAll && !force) return Promise.resolve(state.seckillAll);
    if (seckillPromise && !force) return seckillPromise;
    seckillPromise = (async function () {
      var shops = await getAllShops();
      var groups = await Promise.all(shops.map(async function (s) {
        var vs = await getShopVouchers(s.id);
        return vs.filter(function (v) { return Number(v.type) === 1; }).map(function (v) {
          return Object.assign({}, v, { shopName: s.name, shopImage: firstImage(s.images) });
        });
      }));
      var flat = [];
      groups.forEach(function (g) { flat = flat.concat(g); });
      state.seckillAll = flat;
      seckillPromise = null;
      return flat;
    })().catch(function (e) { seckillPromise = null; throw e; });
    return seckillPromise;
  }

  function findVoucher(voucherId) {
    var found = null;
    Object.keys(state.voucherCache).forEach(function (k) {
      (state.voucherCache[k] || []).forEach(function (v) { if (Number(v.id) === Number(voucherId)) found = v; });
    });
    if (!found && state.seckillAll) {
      state.seckillAll.forEach(function (v) { if (Number(v.id) === Number(voucherId)) found = v; });
    }
    return found;
  }

  function seckillCard(v) {
    return '<div class="sk-card">'
      + '<div class="sk-thumb"><img src="' + esc(v.shopImage || '/images/farm/farm-1.svg') + '" onerror="App.imgFallback(this)" alt=""></div>'
      + '<div class="sk-body">'
      + '  <div class="sk-shop">' + esc(v.shopName || '') + '</div>'
      + '  <div class="sk-title">' + esc(v.title) + '</div>'
      + (v.subTitle ? '<div class="sk-sub">' + esc(v.subTitle) + '</div>' : '')
      + '  <div class="sk-price"><span class="now">' + fmtPrice(v.payValue) + '</span><span class="orig">' + fmtPrice(v.actualValue) + '</span></div>'
      + '  <div class="sk-stock">' + (v.stock != null ? '限量 ' + v.stock + ' 份' : '限量抢购') + '</div>'
      + '  <button class="btn btn-orange btn-block" onclick="App.seckill(' + v.id + ', this)">立即抢购</button>'
      + '</div></div>';
  }

  /* ================= 农场详情 ================= */
  function voucherCard(v, isSeckill) {
    var rules = fmtRules(v.rules);
    var actionHtml = isSeckill
      ? '<span class="v-stock">剩余库存 <b>' + (v.stock != null ? v.stock : '—') + '</b></span>'
        + '<button class="btn btn-orange" onclick="App.seckill(' + v.id + ', this)">立即抢购</button>'
      : '<span class="v-stock v-hint">凭券到农场自提 / 联系配送核销</span>'
        + '<button class="btn btn-outline" onclick="App.tipNormalVoucher()">购买须知</button>';
    return '<div class="v-card' + (isSeckill ? ' v-seckill' : '') + '">'
      + '<div class="v-price-col">'
      + '  <div class="v-now">' + fmtPrice(v.payValue) + '</div>'
      + '  <div class="v-orig">' + fmtPrice(v.actualValue) + '</div>'
      + '  <div class="v-flag">' + (isSeckill ? '限时秒杀' : '团购价') + '</div>'
      + '</div>'
      + '<div class="v-info-col">'
      + '  <div class="v-title">' + esc(v.title) + '</div>'
      + (v.subTitle ? '<div class="v-sub">' + esc(v.subTitle) + '</div>' : '')
      + (rules.length ? '<ul class="v-rules">' + rules.map(function (r) { return '<li>' + esc(r) + '</li>'; }).join('') + '</ul>' : '')
      + '  <div class="v-action">' + actionHtml + '</div>'
      + '</div></div>';
  }

  async function renderShop(id) {
    $app.innerHTML = '<div class="page-loading">正在加载农场信息...</div>';
    try {
      var shop = state.shopCache[id] || (await api.getShop(id));
      if (!shop) { $app.innerHTML = emptyBlock('农场不存在或已下架'); return; }
      state.shopCache[id] = shop;
      var vouchers = await getShopVouchers(id);
      var imgs = imgList(shop.images);
      var seckill = vouchers.filter(function (v) { return Number(v.type) === 1; });
      var normal = vouchers.filter(function (v) { return Number(v.type) === 0; });
      $app.innerHTML = ''
        + '<div class="detail-nav"><a href="#/" class="back">← 返回首页</a></div>'
        + '<section class="shop-hero">'
        + '  <div class="gallery">'
        + '    <img class="gallery-main" src="' + esc(imgs[0] || '/images/farm/farm-1.svg') + '" onerror="App.imgFallback(this)" alt="' + esc(shop.name) + '">'
        + (imgs.length > 1 ? '<div class="gallery-thumbs">' + imgs.map(function (im) {
            return '<img src="' + esc(im) + '" onerror="App.imgFallback(this)" onclick="App.switchGallery(this)" alt="">';
          }).join('') + '</div>' : '')
        + '  </div>'
        + '  <div class="shop-brief">'
        + '    <h1>' + esc(shop.name) + '</h1>'
        + '    <div class="brief-meta"><span class="score">★ ' + (Number(shop.score || 0) / 10).toFixed(1) + '</span>'
        + '      <span>已售 ' + (shop.sold || 0) + '</span><span>' + (shop.comments || 0) + ' 条评价</span><span>人均 ' + fmtPrice(Number(shop.avgPrice || 0) * 100) + '</span></div>'
        + '    <div class="brief-line">📍 ' + esc(shop.area || '') + ' · ' + esc(shop.address || '') + '</div>'
        + '    <div class="brief-line">🕐 营业时间 ' + esc(shop.openHours || '—') + '</div>'
        + '    <div class="brief-tags"><span class="tag">产地直供</span><span class="tag">坏果包赔</span><span class="tag">助农优选</span></div>'
        + '  </div>'
        + '</section>'
        + '<section class="section">'
        + '  <div class="section-head"><h2>⚡ 限时秒杀</h2></div>'
        + (seckill.length ? '<div class="v-list">' + seckill.map(function (v) { return voucherCard(v, true); }).join('') + '</div>' : emptyBlock('该农场暂无秒杀活动'))
        + '</section>'
        + '<section class="section">'
        + '  <div class="section-head"><h2>🛒 团购套餐</h2></div>'
        + (normal.length ? '<div class="v-list">' + normal.map(function (v) { return voucherCard(v, false); }).join('') + '</div>' : emptyBlock('该农场暂无团购套餐'))
        + '</section>';
    } catch (e) {
      $app.innerHTML = errorBlock(e.message);
    }
  }
  function switchGallery(el) {
    var main = el.parentNode.parentNode.querySelector('.gallery-main');
    if (main) main.src = el.src;
  }
  function tipNormalVoucher() {
    toast('团购套餐为到店自提/配送核销；演示环境下在线下单仅开放给「限时秒杀」券，抢它体验完整秒杀链路～', 'info', 3600);
  }

  /* ================= 秒杀专场 ================= */
  async function renderSeckill() {
    $app.innerHTML = ''
      + '<div class="detail-nav"><a href="#/" class="back">← 返回首页</a></div>'
      + '<section class="seckill-banner"><h1>⚡ 限时秒杀专场</h1>'
      + '<p>每日精选产地好物 · 限量抢购 · 每人限购 1 份 · 15 秒未支付自动释放库存</p></section>'
      + '<div class="v-list" id="seckill-list"><div class="page-loading">秒杀活动加载中...</div></div>';
    try {
      var list = await getAllSeckillVouchers(true);
      var box = document.getElementById('seckill-list');
      if (!box) return;
      if (!list.length) { box.innerHTML = emptyBlock('暂无秒杀活动，去首页逛逛吧～'); return; }
      box.innerHTML = list.map(function (v) { return seckillShopCard(v); }).join('');
    } catch (e) {
      var errBox = document.getElementById('seckill-list');
      if (errBox) errBox.innerHTML = errorBlock(e.message);
    }
  }
  function seckillShopCard(v) {
    return '<div class="sk-wide">'
      + '<a class="sk-wide-thumb" href="#/shop/' + (v.shopId || '') + '"><img src="' + esc(v.shopImage || '/images/farm/farm-1.svg') + '" onerror="App.imgFallback(this)" alt=""></a>'
      + '<div class="sk-wide-body">'
      + '  <div class="sk-wide-top"><a class="sk-shop-link" href="#/shop/' + (v.shopId || '') + '">' + esc(v.shopName || '') + '</a><span class="sk-tag">限时秒杀</span></div>'
      + '  <div class="sk-title">' + esc(v.title) + '</div>'
      + (v.subTitle ? '<div class="sk-sub">' + esc(v.subTitle) + '</div>' : '')
      + (fmtRules(v.rules).length ? '<ul class="v-rules">' + fmtRules(v.rules).map(function (r) { return '<li>' + esc(r) + '</li>'; }).join('') + '</ul>' : '')
      + '  <div class="sk-wide-foot">'
      + '    <div class="sk-price"><span class="now">' + fmtPrice(v.payValue) + '</span><span class="orig">' + fmtPrice(v.actualValue) + '</span>'
      + '      <span class="sk-stock">剩余库存 <b>' + (v.stock != null ? v.stock : '—') + '</b></span></div>'
      + '    <button class="btn btn-orange" onclick="App.seckill(' + v.id + ', this)">立即抢购</button>'
      + '  </div>'
      + '</div></div>';
  }

  /* ================= 秒杀操作 ================= */
  function loadLocalOrders() {
    try { return JSON.parse(localStorage.getItem('fg_orders') || '[]'); } catch (e) { return []; }
  }
  function saveLocalOrder(o) {
    var list = loadLocalOrders();
    list.unshift(o);
    localStorage.setItem('fg_orders', JSON.stringify(list.slice(0, 50)));
  }
  async function seckill(voucherId, btn) {
    if (!state.user) { openLoginModal('登录后才能抢购哦～'); return; }
    if (btn && btn.disabled) return;
    if (btn) { btn.disabled = true; btn.textContent = '抢购中...'; }
    try {
      var orderId = await api.seckill(voucherId);
      var v = findVoucher(voucherId);
      var shopName = '';
      if (v) shopName = v.shopName || (v.shopId && state.shopCache[v.shopId] ? state.shopCache[v.shopId].name : '') || '';
      saveLocalOrder({
        orderId: orderId,
        voucherId: voucherId,
        title: v ? v.title : ('秒杀券 #' + voucherId),
        shopName: shopName,
        payValue: v ? v.payValue : null,
        actualValue: v ? v.actualValue : null,
        createdAt: Date.now()
      });
      // 库存已变化，清空券缓存，下次进入页面重新拉取
      state.voucherCache = {};
      state.seckillAll = null;
      toast('抢购成功！订单号 ' + orderId + '，15 秒内未支付将自动关单', 'success', 3200);
      if (btn) btn.textContent = '抢购成功 ✓';
      setTimeout(function () { location.hash = '#/orders'; }, 1200);
    } catch (e) {
      if (e.status === 401) openLoginModal('登录已过期，请重新登录');
      toast(e.message || '抢购失败', 'error', 3000);
      if (btn) { btn.disabled = false; btn.textContent = '立即抢购'; }
    }
  }

  /* ================= 我的订单 ================= */
  function renderOrders() {
    var orders = loadLocalOrders();
    var now = Date.now();
    $app.innerHTML = ''
      + '<div class="detail-nav"><a href="#/" class="back">← 返回首页</a></div>'
      + '<section class="section">'
      + '  <div class="section-head"><h2>📦 我的抢购订单</h2>'
      + (orders.length ? '<button class="btn btn-ghost" onclick="App.clearOrders()">清除本地记录</button>' : '') + '</div>'
      + (orders.length
        ? '<div class="order-list">' + orders.map(function (o) { return orderCard(o, now); }).join('') + '</div>'
        : '<div class="empty"><div class="empty-icon">🧺</div><div>还没有抢购记录，去限时秒杀抢一份产地好物吧～</div><a class="btn btn-orange" href="#/seckill" style="margin-top:14px">去限时秒杀 →</a></div>')
      + '  <div class="note-box"><b>订单说明：</b>秒杀成功后订单由 Redis Stream 异步写入数据库 <code>tb_voucher_order</code>（status=1 未支付）；'
      + '若 15 秒内未支付，后端延迟队列会自动关单（status→3）并回补 Redis 库存。演示项目未接入支付，本页订单号来自接口返回并保存在浏览器本地。</div>'
      + '</section>';
    if (location.hash === '#/orders' && orders.some(function (o) { return Date.now() - o.createdAt <= 15000; })) {
      setTimeout(function () { if (location.hash === '#/orders') renderOrders(); }, 5000);
    }
  }
  function orderCard(o, now) {
    var expired = now - (o.createdAt || 0) > 15000;
    return '<div class="order-card">'
      + '<div class="order-head"><span class="order-id">订单号 <b>' + esc(o.orderId) + '</b></span>'
      + '<span class="order-status' + (expired ? ' expired' : '') + '">' + (expired ? '已关单（超时未支付）' : '待支付 · 15 秒内有效') + '</span></div>'
      + '<div class="order-title">' + esc(o.title) + '</div>'
      + '<div class="order-shop">' + esc(o.shopName || '禾集优选 · 产地直供') + '</div>'
      + '<div class="order-foot"><span>下单时间 ' + fmtDateTime(o.createdAt || now) + '</span>'
      + '<span class="order-price">' + (o.payValue != null ? fmtPrice(o.payValue) : '') + ' <del>' + (o.actualValue != null ? fmtPrice(o.actualValue) : '') + '</del></span></div>'
      + '</div>';
  }
  function clearOrders() {
    localStorage.removeItem('fg_orders');
    toast('已清除本地订单记录');
    renderOrders();
  }

  /* ================= 食记 ================= */
  function blogCard(b) {
    var imgs = imgList(b.images);
    var author = b.name || '匿名农友';
    return '<article class="blog-card">'
      + (imgs.length ? '<div class="blog-imgs">' + imgs.map(function (im) {
          return '<img src="' + esc(im) + '" onerror="App.imgFallback(this)" alt="">';
        }).join('') + '</div>' : '')
      + '<div class="blog-body">'
      + '  <h3>' + esc(b.title) + '</h3>'
      + '  <div class="blog-content">' + (b.content || '') + '</div>'
      + '  <div class="blog-foot">'
      + '    <span class="blog-author"><span class="avatar">' + esc(author.charAt(0)) + '</span>' + esc(author) + '</span>'
      + '    <button class="like-btn' + (b.isLike ? ' liked' : '') + '" onclick="App.likeBlog(' + b.id + ')">❤ ' + (b.liked || 0) + '</button>'
      + '  </div>'
      + '</div></article>';
  }
  async function likeBlog(id) {
    if (!state.user) { openLoginModal('登录后才能点赞哦～'); return; }
    try {
      await api.likeBlog(id);
      state.hotBlogs = undefined;
      loadHotBlogs();
    } catch (e) {
      if (e.status === 401) openLoginModal('登录已过期，请重新登录');
      toast(e.message || '操作失败', 'error');
      if (e.status === 401) { renderNav(); }
    }
  }

  /* ================= 登录 ================= */
  var loginTimer = null;
  function openLoginModal(reason) {
    $modalRoot.innerHTML = ''
      + '<div class="modal-mask" onclick="App.closeLogin(event)">'
      + '  <div class="modal" onclick="event.stopPropagation()">'
      + '    <button class="modal-close" onclick="App.closeLogin()">✕</button>'
      + '    <h3>登录禾集优选</h3>'
      + '    <p class="modal-sub">' + esc(reason || '登录后即可抢购秒杀团购、点赞农场食记') + '</p>'
      + '    <label class="fld"><span>手机号</span><input id="login-phone" maxlength="11" placeholder="请输入 11 位手机号" inputmode="numeric"></label>'
      + '    <div class="fld fld-code"><span>验证码</span><input id="login-code" maxlength="6" placeholder="6 位验证码" inputmode="numeric">'
      + '      <button class="btn btn-outline" id="btn-send-code" onclick="App.sendCode()">获取验证码</button></div>'
      + '    <button class="btn btn-primary btn-block" id="btn-login" onclick="App.submitLogin(this)">登录</button>'
      + '    <div class="modal-tip">演示环境短信不会真实发送：点击「获取验证码」后，请查看<b>后端控制台日志</b>（搜索「发送短信验证码」），或执行 <code>redis-cli -n 1 GET login:code:你的手机号</code></div>'
      + '  </div>'
      + '</div>';
    var inp = document.getElementById('login-phone');
    if (inp) inp.focus();
  }
  function closeLogin(e) {
    if (e && e.target && e.target.className !== 'modal-mask') return;
    $modalRoot.innerHTML = '';
    if (loginTimer) { clearInterval(loginTimer); loginTimer = null; }
  }
  async function sendCode() {
    var inp = document.getElementById('login-phone');
    var phone = inp ? inp.value.trim() : '';
    if (!/^1[3-9]\d{9}$/.test(phone)) { toast('请输入正确的 11 位手机号', 'error'); return; }
    var btn = document.getElementById('btn-send-code');
    if (!btn || btn.disabled) return;
    btn.disabled = true; btn.textContent = '发送中...';
    try {
      await api.sendCode(phone);
      toast('验证码已发送，请查看后端控制台日志', 'success', 3000);
      var n = 60;
      btn.textContent = n + 's 后重发';
      if (loginTimer) clearInterval(loginTimer);
      loginTimer = setInterval(function () {
        n -= 1;
        if (n <= 0) {
          clearInterval(loginTimer); loginTimer = null;
          btn.disabled = false; btn.textContent = '获取验证码';
        } else {
          btn.textContent = n + 's 后重发';
        }
      }, 1000);
    } catch (e) {
      btn.disabled = false; btn.textContent = '获取验证码';
      toast(e.message || '发送失败', 'error');
    }
  }
  async function submitLogin(btn) {
    var phone = (document.getElementById('login-phone') || {}).value || '';
    var code = (document.getElementById('login-code') || {}).value || '';
    phone = phone.trim(); code = code.trim();
    if (!/^1[3-9]\d{9}$/.test(phone)) { toast('请输入正确的 11 位手机号', 'error'); return; }
    if (!/^\d{6}$/.test(code)) { toast('请输入 6 位数字验证码', 'error'); return; }
    btn.disabled = true; btn.textContent = '登录中...';
    try {
      var token = await api.login(phone, code);
      localStorage.setItem('fg_token', token);
      state.user = await api.me();
      closeLogin();
      state.hotBlogs = undefined;
      renderNav();
      toast('登录成功，欢迎 ' + ((state.user && state.user.nickName) || '农友'), 'success');
      router();
    } catch (e) {
      var msg = e.message === 'sb' ? '验证码错误或已过期' : (e.message || '登录失败');
      toast(msg, 'error');
      btn.disabled = false; btn.textContent = '登录';
    }
  }
  function logout() {
    localStorage.removeItem('fg_token');
    state.user = null;
    state.hotBlogs = undefined;
    renderNav();
    toast('已退出登录');
    router();
  }

  /* ================= 暴露给内联事件 & 启动 ================= */
  window.App = {
    doSearch: doSearch,
    clearSearch: clearSearch,
    clearType: clearType,
    pickType: pickType,
    loadMore: loadMore,
    seckill: seckill,
    switchGallery: switchGallery,
    tipNormalVoucher: tipNormalVoucher,
    likeBlog: likeBlog,
    imgFallback: imgFallback,
    openLogin: function () { openLoginModal(); },
    closeLogin: closeLogin,
    sendCode: sendCode,
    submitLogin: submitLogin,
    logout: logout,
    clearOrders: clearOrders
  };

  window.addEventListener('hashchange', router);

  (async function init() {
    renderNav();
    if (localStorage.getItem('fg_token')) {
      try {
        state.user = await api.me();
      } catch (e) {
        state.user = null;
      }
      renderNav();
    }
    router();
  })();
})();
