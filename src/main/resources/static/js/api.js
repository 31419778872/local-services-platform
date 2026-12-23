/* 农产品团购前端 - 接口封装（对接 farm-groupbuy 后端，核心接口路径不变） */
(function (global) {
  'use strict';

  var TOKEN_KEY = 'fg_token';

  function ApiError(message, status, raw) {
    var err = new Error(message);
    err.status = status || 0;
    err.raw = raw || null;
    return err;
  }

  async function request(path, options) {
    var opt = Object.assign({ method: 'GET', body: null }, options || {});
    var headers = {};
    if (opt.body !== null && opt.body !== undefined) {
      headers['Content-Type'] = 'application/json';
    }
    var token = localStorage.getItem(TOKEN_KEY);
    if (token) {
      headers['authorization'] = token;
    }
    var res;
    try {
      res = await fetch(path, {
        method: opt.method,
        headers: headers,
        body: opt.body !== null && opt.body !== undefined ? JSON.stringify(opt.body) : undefined
      });
    } catch (e) {
      throw ApiError('无法连接服务器，请确认后端已在 8083 端口启动', 0);
    }
    if (res.status === 401) {
      localStorage.removeItem(TOKEN_KEY);
      throw ApiError('请先登录', 401);
    }
    var json = null;
    try {
      json = await res.json();
    } catch (e) {
      /* 非 JSON 响应（如 404/500 页面） */
    }
    if (!res.ok) {
      throw ApiError((json && json.errorMsg) || ('服务异常（HTTP ' + res.status + '）'), res.status, json);
    }
    if (!json || json.success !== true) {
      throw ApiError((json && json.errorMsg) || '请求失败', 200, json);
    }
    return json.data;
  }

  global.ApiError = ApiError;
  global.api = {
    sendCode: function (phone) {
      return request('/user/code?phone=' + encodeURIComponent(phone), { method: 'POST' });
    },
    login: function (phone, code) {
      return request('/user/login', { method: 'POST', body: { phone: phone, code: code } });
    },
    me: function () {
      return request('/user/me');
    },
    getTypes: function () {
      return request('/shop-type/list');
    },
    getShopsByType: function (typeId, current) {
      return request('/shop/of/type?typeId=' + encodeURIComponent(typeId) + '&current=' + (current || 1));
    },
    getShopsByName: function (name, current) {
      return request('/shop/of/name?name=' + encodeURIComponent(name || '') + '&current=' + (current || 1));
    },
    getShop: function (id) {
      return request('/shop/' + id);
    },
    getVouchers: function (shopId) {
      return request('/voucher/list/' + shopId);
    },
    getHotBlogs: function (current) {
      return request('/blog/hot?current=' + (current || 1));
    },
    likeBlog: function (id) {
      return request('/blog/like/' + id, { method: 'PUT' });
    },
    seckill: function (voucherId) {
      return request('/voucher-order/seckill/' + voucherId, { method: 'POST' });
    }
  };
})(window);
