/*
 * HTMLHub 网络桥 shim
 * 作用：把页面里的跨域 fetch / XMLHttpRequest 劫持到原生 OkHttp，绕过 WebView 的 CORS 限制。
 * 由 WebActivity 在返回 HTML 时自动内联注入到 <head> 最前面，页面代码无需改动。
 */
(function () {
  if (window.__hubShimReady) return;
  window.__hubShimReady = true;

  var hasBridge = typeof window.Android !== 'undefined' && typeof window.Android.request === 'function';
  var pending = {};
  var seq = 0;

  function hubCb(id, ok, status, headersJson, body, err) {
    var p = pending[id];
    if (!p) return;
    delete pending[id];
    if (!ok) {
      p.reject(new TypeError(err || 'Network request failed'));
      return;
    }
    var h = {};
    try { h = JSON.parse(headersJson || '{}'); } catch (e) {}
    var text = body == null ? '' : String(body);
    try {
      p.resolve(new Response(text, { status: status || 200, statusText: '', headers: h }));
    } catch (e) {
      p.resolve(text);
    }
  }
  window.__hubHttpCb = hubCb;

  function callNative(url, method, headers, body) {
    return new Promise(function (resolve, reject) {
      if (!hasBridge) {
        reject(new TypeError('原生桥接不可用（是否在 App 内打开？）'));
        return;
      }
      var id = 'h' + (++seq) + '_' + Date.now();
      pending[id] = { resolve: resolve, reject: reject };
      try {
        Android.request(id, url, method || 'GET', JSON.stringify(headers || {}),
          body == null ? '' : String(body));
      } catch (e) {
        delete pending[id];
        reject(e);
      }
    });
  }

  function normHeaders(h) {
    var out = {};
    if (!h) return out;
    if (typeof h.forEach === 'function' && typeof h.get === 'function') {
      h.forEach(function (v, k) { out[k] = v; });
      return out;
    }
    if (Array.isArray(h)) {
      for (var i = 0; i < h.length; i++) {
        if (h[i] && h[i].length >= 2) out[h[i][0]] = h[i][1];
      }
      return out;
    }
    for (var k in h) if (Object.prototype.hasOwnProperty.call(h, k)) out[k] = h[k];
    return out;
  }

  var origFetch = window.fetch ? window.fetch.bind(window) : null;
  var origXHR = window.XMLHttpRequest;

  function absolutize(u) {
    try { return new URL(u, location.href).href; } catch (e) { return String(u || ''); }
  }
  function isLocal(abs) { return abs.indexOf(location.origin) === 0; }

  /* ---- fetch ---- */
  window.fetch = function (input, init) {
    init = init || {};
    var raw = (typeof input === 'string') ? input : (input && input.url) || '';
    var abs = absolutize(raw);
    var method = (init.method || (input && input.method) || 'GET').toUpperCase();
    var body = init.body;

    if (isLocal(abs) && origFetch) return origFetch(input, init);

    if (!/^https?:\/\//i.test(abs)) {
      if (origFetch) return origFetch(input, init);
      return Promise.reject(new TypeError('不支持的地址：' + raw));
    }
    if (typeof FormData !== 'undefined' && body instanceof FormData) {
      return Promise.reject(new TypeError('FormData 暂不支持，请改用字符串或 URLSearchParams'));
    }
    if (typeof Blob !== 'undefined' && body instanceof Blob) {
      return Promise.reject(new TypeError('Blob 请求体暂不支持，请改用字符串'));
    }
    if (body != null && typeof body !== 'string') body = String(body);

    return callNative(abs, method, normHeaders(init.headers || (input && input.headers)), body);
  };

  /* ---- XMLHttpRequest ---- */
  function HubXHR() {
    this.readyState = 0;
    this.status = 0;
    this.statusText = '';
    this.response = '';
    this.responseText = '';
    this.responseType = '';
    this.withCredentials = false;
    this.onload = null;
    this.onerror = null;
    this.onreadystatechange = null;
    this.onloadend = null;
    this._headers = {};
    this._method = 'GET';
    this._url = '';
  }
  var P = HubXHR.prototype;

  function fire(x, name) {
    var fn = x[name];
    if (typeof fn === 'function') {
      try { fn.call(x, { type: name.slice(2) }); } catch (e) {}
    }
  }
  function setReady(x, v) {
    x.readyState = v;
    fire(x, 'onreadystatechange');
  }

  P.open = function (method, url) {
    this._method = (method || 'GET').toUpperCase();
    this._url = url || '';
    setReady(this, 1);
  };
  P.setRequestHeader = function (k, v) { this._headers[String(k)] = String(v); };
  P.getAllResponseHeaders = function () { return this._rawHeaders || ''; };
  P.getResponseHeader = function (k) {
    var m = (this._headerMap || {})[String(k).toLowerCase()];
    return m === undefined ? null : m;
  };
  P.abort = function () { this.readyState = 0; };

  P.send = function (body) {
    var self = this;
    var abs = absolutize(this._url);

    /* 本地同源资源交给原生 XHR */
    if (isLocal(abs) && origXHR) {
      var x = new origXHR();
      x.onreadystatechange = function () {
        self.readyState = x.readyState;
        self.status = x.status;
        self.statusText = x.statusText;
        self.responseText = x.responseText;
        self.response = x.response;
        fire(self, 'onreadystatechange');
        if (x.readyState === 4) {
          fire(self, 'onload');
          fire(self, 'onloadend');
        }
      };
      x.onerror = function () {
        fire(self, 'onerror');
        fire(self, 'onloadend');
      };
      x.open(this._method, this._url);
      for (var k in this._headers) {
        if (Object.prototype.hasOwnProperty.call(this._headers, k)) {
          x.setRequestHeader(k, this._headers[k]);
        }
      }
      x.send(body == null ? null : body);
      return;
    }

    callNative(abs, this._method, this._headers, body).then(function (res) {
      return res.text().then(function (text) {
        self.status = res.status;
        self.statusText = '';
        self.responseText = text;
        if (self.responseType === 'json') {
          try { self.response = JSON.parse(text); } catch (e) { self.response = null; }
          self.responseText = text;
        } else {
          self.response = text;
        }
        var raw = '';
        var map = {};
        res.headers.forEach(function (v, k) {
          raw += k + ': ' + v + '\r\n';
          map[k.toLowerCase()] = v;
        });
        self._rawHeaders = raw;
        self._headerMap = map;
        setReady(self, 4);
        fire(self, 'onload');
        fire(self, 'onloadend');
      });
    }).catch(function (e) {
      self.status = 0;
      self.responseText = '';
      setReady(self, 4);
      fire(self, 'onerror');
      fire(self, 'onloadend');
    });
  };

  window.XMLHttpRequest = HubXHR;
})();
