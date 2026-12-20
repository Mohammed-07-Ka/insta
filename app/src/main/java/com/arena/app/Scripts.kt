package com.arena.app

import org.json.JSONObject

internal val THEME_REPORT_JS = """
(function(){
  try {
    if (window.__arenaThemeHooked) { if (window.__arenaThemeReport) window.__arenaThemeReport(); return; }
    window.__arenaThemeHooked = true;
    var last = null;
    function isDark() {
      var de = document.documentElement;
      if (!de) return false;
      if (de.classList && de.classList.contains('dark')) return true;
      if (de.classList && de.classList.contains('light')) return false;
      var inlineScheme = (de.style && de.style.colorScheme || '').toLowerCase();
      if (inlineScheme.indexOf('dark') !== -1) return true;
      if (inlineScheme.indexOf('light') !== -1) return false;
      var scheme = '';
      try { scheme = (getComputedStyle(de).colorScheme || '').toLowerCase(); } catch (e) {}
      if (scheme.indexOf('dark') !== -1 && scheme.indexOf('light') === -1) return true;
      if (scheme.indexOf('light') !== -1 && scheme.indexOf('dark') === -1) return false;
      var el = document.body || de;
      try {
        var bg = getComputedStyle(el).backgroundColor;
        var m = bg && bg.match(/rgba?\(\s*([\d.]+)[,\s]+([\d.]+)[,\s]+([\d.]+)(?:[,\s\/]+([\d.]+))?\s*\)/i);
        if (m) {
          var alpha = m[4] === undefined ? 1 : parseFloat(m[4]);
          if (alpha > 0.05) {
            var lum = 0.2126 * parseFloat(m[1]) + 0.7152 * parseFloat(m[2]) + 0.0722 * parseFloat(m[3]);
            return lum < 128;
          }
        }
      } catch (e) {}
      return !!(window.matchMedia && matchMedia('(prefers-color-scheme: dark)').matches);
    }
    function report() {
      var dark = isDark();
      if (dark === last) return;
      last = dark;
      try { AndroidTheme.setDark(dark); } catch (e) {}
    }
    window.__arenaThemeReport = report;
    report();
    var de = document.documentElement;
    if (de && window.MutationObserver) {
      new MutationObserver(report).observe(de, { attributes: true, attributeFilter: ['class', 'style', 'data-theme'] });
    }
    if (document.body && window.MutationObserver) {
      new MutationObserver(report).observe(document.body, { attributes: true, attributeFilter: ['class', 'style'] });
    }
    try { matchMedia('(prefers-color-scheme: dark)').addEventListener('change', report); } catch (e) {}
    setInterval(report, 1500);
  } catch (e) {}
})();
""".trimIndent()

internal val KEYBOARD_FALLBACK_JS = """
(function(){
  try {
    if (window.__arenaKeyboardHooked) return;
    window.__arenaKeyboardHooked = true;
    document.addEventListener('focusin', function(event) {
      var el = event.target;
      if (!el || !el.tagName) return;
      var tag = el.tagName.toLowerCase();
      if (tag !== 'input' && tag !== 'textarea' && tag !== 'select' && !el.isContentEditable) return;
      setTimeout(function() {
        try {
          el.scrollIntoView({ block: 'center' });
        } catch (e) {
          try { el.scrollIntoView(); } catch (e2) {}
        }
      }, 300);
    }, true);
  } catch (e) {}
})();
""".trimIndent()

internal fun buildBlobDownloadScript(url: String, fileName: String, mimeType: String, token: String): String {
    val quotedUrl = JSONObject.quote(url)
    val quotedName = JSONObject.quote(fileName)
    val quotedMime = JSONObject.quote(mimeType)
    val quotedToken = JSONObject.quote(token)
    return """
(function(){
  var url = $quotedUrl;
  var fileName = $quotedName;
  var mimeType = $quotedMime;
  var token = $quotedToken;
  var CHUNK = 262144;
  function readBase64(blob) {
    return new Promise(function(resolve, reject) {
      var reader = new FileReader();
      reader.onload = function() {
        var result = String(reader.result || '');
        var comma = result.indexOf(',');
        resolve(comma >= 0 ? result.slice(comma + 1) : '');
      };
      reader.onerror = function() { reject(reader.error || new Error('read failed')); };
      reader.readAsDataURL(blob);
    });
  }
  (async function() {
    var started = false;
    var done = false;
    function cancelIfUnfinished() {
      if (done) return;
      done = true;
      try { AndroidDownload.cancelDownload(token); } catch (e) {}
    }
    try { window.addEventListener('pagehide', cancelIfUnfinished); } catch (e) {}
    try {
      var response = await fetch(url);
      if (!response.ok && response.status !== 0) throw new Error('HTTP ' + response.status);
      var blob = await response.blob();
      var type = (blob.type || mimeType || 'application/octet-stream').split(';')[0].trim() || 'application/octet-stream';
      if (!window.AndroidDownload) throw new Error('download bridge unavailable');
      if (!AndroidDownload.beginDownload(token, fileName, type)) throw new Error('cannot create file');
      started = true;
      for (var offset = 0; offset < blob.size; offset += CHUNK) {
        var part = blob.slice(offset, Math.min(blob.size, offset + CHUNK));
        var data = await readBase64(part);
        if (!AndroidDownload.appendChunk(token, data)) throw new Error('write failed');
      }
      AndroidDownload.finishDownload(token);
      done = true;
    } catch (err) {
      done = true;
      if (started) { try { AndroidDownload.cancelDownload(token); } catch (e) {} }
      try { AndroidDownload.reportFailure(token, String(err && err.message || err)); } catch (e) {}
    }
  })();
})();
""".trimIndent()
}