/*
 * Android app shim. MainActivity injects this at the top of index.html when it
 * serves the page, so it runs before the page's own scripts. It fills in
 * browser features Android's WebView lacks, so the scheduler behaves as it does
 * in Chrome. index.html itself needs no changes; replace it freely.
 *
 * Covers: file downloads (blob:/data: links), window.open to WhatsApp or other
 * sites, navigator.share (text and files), navigator.clipboard.writeText,
 * navigator.wakeLock, window.print, and status/navigation bar colours.
 */
(function () {
  'use strict';
  var A = window.AndroidApp;
  if (!A) return;
  window.isAndroidApp = true;

  function def(obj, prop, val) {
    try {
      Object.defineProperty(obj, prop, { value: val, configurable: true, writable: true });
    } catch (e) { /* leave the original */ }
  }

  function absUrl(u) {
    try { return new URL(u, location.href).href; } catch (e) { return String(u); }
  }

  function isAppUrl(u) {
    return u.indexOf(location.origin + '/') === 0 || u === location.origin;
  }

  // ------------------------------------------------------------ downloads

  // Remember blobs so a download still works when the page revokes its URL
  // straight after clicking the link (the usual pattern).
  var blobs = new Map();
  var createURL = URL.createObjectURL.bind(URL);
  var revokeURL = URL.revokeObjectURL.bind(URL);
  URL.createObjectURL = function (obj) {
    var u = createURL(obj);
    if (obj instanceof Blob) blobs.set(u, obj);
    return u;
  };
  URL.revokeObjectURL = function (u) {
    setTimeout(function () { blobs.delete(u); revokeURL(u); }, 60000);
  };

  function blobToBase64(blob) {
    return new Promise(function (resolve, reject) {
      var r = new FileReader();
      r.onload = function () {
        var s = String(r.result);
        resolve(s.slice(s.indexOf(',') + 1));
      };
      r.onerror = function () { reject(r.error); };
      r.readAsDataURL(blob);
    });
  }

  function utf8ToBase64(str) {
    var bytes = new TextEncoder().encode(str), bin = '';
    for (var i = 0; i < bytes.length; i += 0x8000) {
      bin += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
    }
    return btoa(bin);
  }

  function parseDataUrl(u) {
    var comma = u.indexOf(',');
    var meta = u.slice(5, comma), body = u.slice(comma + 1);
    var mime = meta.split(';')[0] || 'text/plain';
    if (/;base64/i.test(meta)) return { mime: mime, b64: body.replace(/\s/g, '') };
    var text;
    try { text = decodeURIComponent(body); } catch (e) { text = body; }
    return { mime: mime, b64: utf8ToBase64(text) };
  }

  function saveHref(href, name) {
    if (/^data:/i.test(href)) {
      var d = parseDataUrl(href);
      A.saveFile(name || '', d.mime, d.b64);
      return true;
    }
    if (/^blob:/i.test(href)) {
      var known = blobs.get(href);
      var get = known ? Promise.resolve(known) : fetch(href).then(function (r) { return r.blob(); });
      get.then(function (blob) {
        return blobToBase64(blob).then(function (b64) {
          A.saveFile(name || blob.name || '', blob.type || '', b64);
        });
      }).catch(function (e) { A.toast('Could not save the file: ' + e); });
      return true;
    }
    return false;
  }

  function handleDownloadLink(a) {
    if (!a || !a.hasAttribute || !a.hasAttribute('download')) return false;
    var href = a.href || '';
    if (/^(blob|data):/i.test(href)) return saveHref(href, a.getAttribute('download'));
    if (/^https?:/i.test(href) && !isAppUrl(href)) { A.openExternal(href); return true; }
    return false;
  }

  // a.click() on a link that was never added to the page (the common export pattern)
  var anchorClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (handleDownloadLink(this)) return;
    return anchorClick.apply(this, arguments);
  };

  // Download links tapped on the page. Bubble phase, so the page's own handlers run first.
  window.addEventListener('click', function (e) {
    if (e.defaultPrevented) return;
    var t = e.target;
    var a = t && t.closest ? t.closest('a[download]') : null;
    if (a && handleDownloadLink(a)) e.preventDefault();
  });

  // ------------------------------------------------------------ window.open

  function stubWindow(url) {
    return {
      closed: false, opener: window, location: { href: url },
      close: function () { this.closed = true; },
      focus: function () {}, blur: function () {}, postMessage: function () {}
    };
  }

  var openWindow = window.open;
  window.open = function (url) {
    if (url) {
      var abs = absUrl(url);
      if (/^(blob|data):/i.test(abs)) { saveHref(abs, ''); return stubWindow(abs); }
      if (!isAppUrl(abs) && !/^(about|javascript):/i.test(abs)) {
        A.openExternal(abs);           // wa.me, Google Sheets, any website → its app
        return stubWindow(abs);
      }
    }
    return openWindow.apply(window, arguments);
  };

  // ------------------------------------------------------------ share sheet

  def(navigator, 'share', function (data) {
    data = data || {};
    var text = [data.text, data.url].filter(Boolean).join('\n');
    var files = Array.prototype.slice.call(data.files || []);
    if (!files.length) {
      A.shareText(data.title || '', text);
      return Promise.resolve();
    }
    return Promise.all(files.map(function (f) {
      return blobToBase64(f).then(function (b64) {
        return { name: f.name || '', mime: f.type || '', data: b64 };
      });
    })).then(function (list) {
      A.shareFiles(JSON.stringify(list), data.title || '', text);
    });
  });
  def(navigator, 'canShare', function () { return true; });

  // ------------------------------------------------------------ clipboard

  var nativeClip = navigator.clipboard;
  def(navigator, 'clipboard', {
    writeText: function (t) { A.copyText(String(t)); return Promise.resolve(); },
    readText: function () {
      return nativeClip && nativeClip.readText ? nativeClip.readText()
        : Promise.reject(new Error('Clipboard read is not available'));
    },
    write: function (items) {
      return nativeClip && nativeClip.write ? nativeClip.write(items)
        : Promise.reject(new Error('Clipboard write is not available'));
    },
    read: function () {
      return nativeClip && nativeClip.read ? nativeClip.read()
        : Promise.reject(new Error('Clipboard read is not available'));
    }
  });

  // ------------------------------------------------------------ keep screen on

  var locks = [];
  function syncLocks() { A.keepScreenOn(locks.length > 0); }
  function makeLock() {
    var listeners = [];
    var lock = {
      type: 'screen', released: false, onrelease: null,
      release: function () {
        if (lock.released) return Promise.resolve();
        lock.released = true;
        locks = locks.filter(function (l) { return l !== lock; });
        syncLocks();
        var ev = { type: 'release', target: lock };
        if (typeof lock.onrelease === 'function') lock.onrelease(ev);
        listeners.forEach(function (fn) { try { fn(ev); } catch (e) { } });
        return Promise.resolve();
      },
      addEventListener: function (type, fn) { if (type === 'release') listeners.push(fn); },
      removeEventListener: function (type, fn) {
        listeners = listeners.filter(function (f) { return f !== fn; });
      }
    };
    return lock;
  }
  def(navigator, 'wakeLock', {
    request: function () {
      var lock = makeLock();
      locks.push(lock);
      syncLocks();
      return Promise.resolve(lock);
    }
  });
  // Like Chrome: locks end when the app goes to the background; pages re-request on return.
  document.addEventListener('visibilitychange', function () {
    if (document.visibilityState === 'hidden') locks.slice().forEach(function (l) { l.release(); });
  });

  // ------------------------------------------------------------ print

  def(window, 'print', function () { A.print(document.title || ''); });

  // ------------------------------------------------------------ Android Back button

  // MainActivity asks this first. A page can define window.onAndroidBack() returning true
  // when it handled Back; otherwise a visible in-page back button is pressed (the
  // scheduler's "← Back" on the Share view). Returning false lets the app go to the background.
  window.__androidBack = function () {
    if (typeof window.onAndroidBack === 'function') return !!window.onAndroidBack();
    var b = document.querySelector('[data-android-back], [data-a="closeshare"]');
    if (b && b.getClientRects().length) { b.click(); return true; }
    return false;
  };

  // ------------------------------------------------------------ system bar colours

  // Normalises any CSS colour ("teal", hsl(), #abc) to #rrggbb / rgba() without touching the DOM.
  var ctx;
  function normColor(c) {
    c = (c || '').trim();
    if (!c) return '';
    if (!ctx) ctx = document.createElement('canvas').getContext('2d');
    ctx.fillStyle = '#010203';
    ctx.fillStyle = c;
    var v = String(ctx.fillStyle);
    return v === '#010203' && c.toLowerCase() !== '#010203' ? '' : v;
  }

  function opaqueBg(el) {
    for (; el && el.nodeType === 1; el = el.parentElement) {
      var c = getComputedStyle(el).backgroundColor;
      var m = /rgba?\(([^)]+)\)/.exec(c);
      if (!m) continue;
      var p = m[1].split(/[\s,\/]+/);
      if (p.length < 4 || parseFloat(p[3]) >= 0.5) return c;
    }
    return '';
  }

  function themeColor() {
    var metas = document.querySelectorAll('meta[name="theme-color"]');
    for (var i = 0; i < metas.length; i++) {
      var media = metas[i].getAttribute('media');
      if (!media || matchMedia(media).matches) return normColor(metas[i].getAttribute('content'));
    }
    return '';
  }

  // A fixed or sticky bar at the screen edge (header, footer, tab bar), if there is one.
  function pinned(el) {
    for (; el && el.nodeType === 1; el = el.parentElement) {
      var pos = getComputedStyle(el).position;
      if (pos === 'fixed' || pos === 'sticky') return el;
    }
    return null;
  }

  var lastBars = '';
  function reportBars() {
    if (!document.body) return;
    var w = innerWidth, h = innerHeight;
    var page = opaqueBg(document.body) || opaqueBg(document.documentElement);
    // Status bar: theme-color, else a pinned header, else the page background.
    var top = themeColor() || opaqueBg(pinned(document.elementFromPoint(w / 2, 1))) || page;
    // Navigation bar: a pinned footer, else the page background (stays put while scrolling).
    var bottom = opaqueBg(pinned(document.elementFromPoint(w / 2, h - 1))) || page || top;
    var key = top + '|' + bottom;
    if (top && key !== lastBars) { lastBars = key; A.setBarColors(top, bottom); }
  }

  var barTimer = 0;
  function queueBars() {
    clearTimeout(barTimer);
    barTimer = setTimeout(reportBars, 200);
  }

  document.addEventListener('DOMContentLoaded', function () {
    reportBars();
    new MutationObserver(queueBars).observe(document.documentElement, {
      subtree: true, childList: true, attributes: true,
      attributeFilter: ['class', 'style', 'data-theme', 'content', 'hidden', 'open']
    });
  });
  window.addEventListener('load', queueBars);
  window.addEventListener('resize', queueBars);
  window.addEventListener('scroll', queueBars, { passive: true, capture: true });
})();
