package com.dsh.vbz.plugin.douyin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * 注入到抖音官方 WebView 的采集脚本与取值辅助。
 *
 * 脚本只泡取页面自身对官方 `/aweme/v1/web/aweme/post/` 接口的响应，
 * 不读取、不导出 Cookie/token，也不调用任何非官方域名。
 */
object DouyinCaptureScript {
    const val API_MARK = "/aweme/v1/web/aweme/post/"

    val ORIGIN_RULES: Set<String> = setOf(
        "https://douyin.com",
        "https://*.douyin.com",
        "https://iesdouyin.com",
        "https://*.iesdouyin.com",
    )

    val CAPTURE_SCRIPT = """
(function () {
  if (window.__vbzDouyinCaptureInstalled) return;
  window.__vbzDouyinCaptureInstalled = true;
  window.__vbzDouyinCaptured = window.__vbzDouyinCaptured || [];
  window.__vbzDouyinCursor = window.__vbzDouyinCursor || 0;
  var API_MARK = '/aweme/v1/web/aweme/post/';
  function record(url, text) {
    try {
      if (!url || String(url).indexOf(API_MARK) < 0 || !text) return;
      var arr = window.__vbzDouyinCaptured;
      if (arr.length > 400) arr.splice(0, arr.length - 400);
      arr.push({ url: String(url), body: String(text) });
    } catch (e) {}
  }
  try {
    var origFetch = window.fetch;
    if (typeof origFetch === 'function') {
      window.fetch = function (input, init) {
        var requestUrl = '';
        try {
          requestUrl = typeof input === 'string' ? input : (input && input.url ? input.url : '');
        } catch (e) {}
        var promise = origFetch.apply(this, arguments);
        try {
          if (promise && typeof promise.then === 'function') {
            promise.then(function (resp) {
              try {
                var finalUrl = resp && resp.url ? resp.url : requestUrl;
                if (String(finalUrl).indexOf(API_MARK) >= 0 && resp && typeof resp.clone === 'function') {
                  resp.clone().text().then(function (text) { record(finalUrl, text); }).catch(function () {});
                }
              } catch (e) {}
            }).catch(function () {});
          }
        } catch (e) {}
        return promise;
      };
    }
  } catch (e) {}
  try {
    var origOpen = XMLHttpRequest.prototype.open;
    var origSend = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.open = function (method, url) {
      this.__vbzDouyinUrl = url == null ? '' : String(url);
      return origOpen.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function () {
      var xhr = this;
      var url = xhr.__vbzDouyinUrl || '';
      if (String(url).indexOf(API_MARK) >= 0) {
        xhr.addEventListener('load', function () {
          try {
            var text = '';
            if (xhr.responseType === '' || xhr.responseType === 'text') {
              text = xhr.responseText;
            } else if (xhr.responseType === 'json') {
              text = JSON.stringify(xhr.response);
            }
            record(url, text);
          } catch (e) {}
        });
      }
      return origSend.apply(this, arguments);
    };
  } catch (e) {}
})();
""".trimIndent()

    val DRAIN_SCRIPT = """
(function () {
  try {
    var arr = window.__vbzDouyinCaptured || [];
    var cursor = window.__vbzDouyinCursor || 0;
    if (arr.length < cursor) cursor = 0;
    var items = arr.slice(cursor);
    window.__vbzDouyinCursor = arr.length;
    return JSON.stringify(items);
  } catch (e) {
    return '[]';
  }
})()
""".trimIndent()

    val SCROLL_SCRIPT = """
(function () {
  try {
    var all = document.querySelectorAll('*');
    for (var i = 0; i < all.length; i++) {
      var e = all[i];
      try {
        var s = getComputedStyle(e);
        if (/(auto|scroll)/.test(s.overflowY) && e.scrollHeight > e.clientHeight + 80) {
          e.scrollTop = e.scrollHeight;
        }
      } catch (err) {}
    }
    try { window.scrollTo(0, document.documentElement.scrollHeight); } catch (err) {}
    try {
      var texts = ['加载更多', '查看更多', '展开更多'];
      for (var t = 0; t < texts.length; t++) {
        var found = false;
        for (var j = 0; j < all.length; j++) {
          var el = all[j];
          if (el.children && el.children.length === 0) {
            var txt = (el.innerText || el.textContent || '').trim();
            if (txt === texts[t]) {
              el.click();
              found = true;
              break;
            }
          }
        }
        if (found) break;
      }
    } catch (err) {}
    return 'ok';
  } catch (e) {
    return 'error';
  }
})()
""".trimIndent()

    val META_SCRIPT = """
(function () {
  try {
    var body = document.body ? (document.body.innerText || '') : '';
    return JSON.stringify({
      title: document.title || '',
      url: location.href || '',
      body: body.slice(0, 8000)
    });
  } catch (e) {
    return '{}';
  }
})()
""".trimIndent()

    /**
     * 只探测页面上是否仍有可见“登录”入口及用户区域，用于登录完成后自动返回；
     * 不读取 Cookie、localStorage 或 token。
     */
    val LOGIN_STATE_SCRIPT = """
(function () {
  try {
    var loginVisible = false;
    var nodes = document.querySelectorAll('button, a, div, span');
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      var rect = el.getBoundingClientRect();
      if (!rect || rect.width <= 0 || rect.height <= 0) continue;
      var txt = (el.innerText || '').trim();
      if (txt === '登录' && rect.width < 240 && rect.height < 100) {
        loginVisible = true;
        break;
      }
    }
    var href = location.href || '';
    var loginUrl = href.indexOf('/login') >= 0 || href.indexOf('passport') >= 0;
    var body = (document.body && document.body.innerText) ? document.body.innerText : '';
    var hasAvatar = !!document.querySelector('img[src*="aweme-avatar"], img[src*="avatar"], [class*="avatar"]');
    var hasUserEntry = body.indexOf('我的') >= 0 || body.indexOf('消息') >= 0 || body.indexOf('投稿') >= 0;
    var loggedIn = !loginVisible && !loginUrl && body.length > 30 && (hasAvatar || hasUserEntry);
    return JSON.stringify({
      href: href,
      title: document.title || '',
      loginVisible: loginVisible,
      loggedIn: loggedIn,
      bodyLength: body.length
    });
  } catch (e) {
    return JSON.stringify({ href: '', title: '', loginVisible: false, loggedIn: false, error: String(e) });
  }
})()
""".trimIndent()

    private val json = Json

    /** `evaluateJavascript` 会把返回值再编码成 JSON 字符串，这里拆两层得到脚本返回的文本。 */
    fun decodeEvaluateString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        val element = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return null
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    fun parseLoginState(rawJson: String?): Boolean {
        if (rawJson.isNullOrBlank()) return false
        val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() as? JsonObject
            ?: return false
        val primitive = root["loggedIn"] as? JsonPrimitive ?: return false
        return primitive.booleanOrNull ?: primitive.content.toBooleanStrictOrNull() ?: false
    }
}
