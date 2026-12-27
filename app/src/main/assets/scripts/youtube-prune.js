// prune層（最小化版）。旧ねこぶらうざの広いキー削除＋ADUNIT書換えは持ち込まず、
// docs/DESIGN.md の実験順序どおり adPlacements / playerAds / adSlots の
// 3キーだけを undefined 化する。status や ytInitialData には触れない。
(function () {
  'use strict';
  if (window.__totoPruneInstalled) return;
  window.__totoPruneInstalled = true;

  var AD_KEYS = ['adPlacements', 'playerAds', 'adSlots'];

  function pruneAds(obj, depth) {
    if (!obj || typeof obj !== 'object' || depth > 12) return;
    for (var key in obj) {
      if (AD_KEYS.indexOf(key) !== -1) {
        obj[key] = undefined;
      } else {
        pruneAds(obj[key], depth + 1);
      }
    }
  }

  // 初期player応答
  var initial;
  try {
    Object.defineProperty(window, 'ytInitialPlayerResponse', {
      get: function () { return initial; },
      set: function (v) { pruneAds(v, 0); initial = v; },
      configurable: true
    });
  } catch (e) {}

  function isPlayerUrl(url) {
    return /\/youtubei\/v1\/(player|next)(\?|$)/.test(url || '');
  }

  // fetch 経路
  var origFetch = window.fetch;
  if (origFetch) {
    window.fetch = function () {
      var args = arguments;
      var reqUrl = typeof args[0] === 'string' ? args[0]
        : (args[0] && args[0].url) || '';
      return origFetch.apply(this, args).then(function (res) {
        if (!isPlayerUrl(reqUrl)) return res;
        return res.clone().json().then(function (json) {
          pruneAds(json, 0);
          return new Response(JSON.stringify(json), {
            status: res.status, statusText: res.statusText, headers: res.headers
          });
        }).catch(function () { return res; });
      });
    };
  }

  // XHR 経路（旧実装の穴埋め）
  var origOpen = XMLHttpRequest.prototype.open;
  var origSend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function (method, url) {
    this.__totoUrl = url;
    return origOpen.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function () {
    var xhr = this;
    if (isPlayerUrl(xhr.__totoUrl)) {
      xhr.addEventListener('readystatechange', function () {
        if (xhr.readyState !== 4) return;
        try {
          if (xhr.responseType === '' || xhr.responseType === 'text') {
            var json = JSON.parse(xhr.responseText);
            pruneAds(json, 0);
            Object.defineProperty(xhr, 'responseText', { value: JSON.stringify(json) });
            Object.defineProperty(xhr, 'response', { value: JSON.stringify(json) });
          }
        } catch (e) {}
      });
    }
    return origSend.apply(this, arguments);
  };
})();
