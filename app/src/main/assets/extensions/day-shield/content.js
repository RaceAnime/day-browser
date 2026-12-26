// Day Shield content script: cookie-banner cosmetic suppressor + deep pre-play media scanner
(function () {
  const COOKIE_CSS = `
    #onetrust-consent-sdk, .onetrust-pc-dark-filter,
    #CybotCookiebotDialog, #CybotCookiebotDialogBodyUnderlay,
    .qc-cmp2-container, #usercentrics-root,
    .cc-window, .cc-banner, .cookie-consent, .cookie-banner,
    #cookie-notice, #cookie-law-info-bar, #cookiebanner,
    .gdpr-banner, .cmp-container, [id*="sp_message_container_"] {
      display: none !important;
      visibility: hidden !important;
      pointer-events: none !important;
    }
  `;

  const sentUrls = new Set();

  function injectCookieHider() {
    try {
      if (document.getElementById("__day_shield_css__")) return;
      const style = document.createElement("style");
      style.id = "__day_shield_css__";
      style.textContent = COOKIE_CSS;
      (document.head || document.documentElement).appendChild(style);
    } catch (_) {}
  }

  function cleanTitle() {
    return (document.title || "").replace(/\s*-\s*YouTube$/i, "").trim();
  }

  function emitMedia(rawUrl, mime, label, size) {
    if (!rawUrl || typeof rawUrl !== "string") return;
    const url = rawUrl.trim();
    if (!/^https?:\/\//i.test(url)) return;
    if (sentUrls.has(url)) return;
    if (sentUrls.size > 400) sentUrls.clear();
    sentUrls.add(url);
    try {
      browser.runtime.sendMessage({
        type: "dom_media",
        url: url,
        mime: mime || "",
        label: label || "",
        size: Number(size) || -1,
        page: location.href,
        title: cleanTitle()
      }).catch(() => {});
    } catch (_) {}
  }

  function unescapeJsonUrl(s) {
    return s
      .replace(/\\\//g, "/")
      .replace(/\\u0026/gi, "&")
      .replace(/\\u003d/gi, "=")
      .replace(/\\u002f/gi, "/")
      .replace(/&amp;/g, "&");
  }

  // 1. Scan <video>, <audio>, <source> tags (including lazy data-src attributes)
  function scanMediaTags() {
    const els = document.querySelectorAll("video, audio, video source, audio source");
    for (const el of els) {
      const attrs = [
        el.currentSrc,
        el.getAttribute("src"),
        el.getAttribute("data-src"),
        el.getAttribute("data-video-url"),
        el.getAttribute("data-mp4"),
        el.getAttribute("data-hls")
      ];
      for (const a of attrs) {
        if (a && /^https?:\/\//i.test(a)) {
          emitMedia(a, el.getAttribute("type") || (el.tagName.toLowerCase().includes("audio") ? "audio/*" : "video/*"), "", -1);
        }
      }
    }
  }

  // 2. Scan OpenGraph / Twitter meta tags & JSON-LD contentUrl (available BEFORE playing!)
  function scanMetaAndLdJson() {
    const metas = document.querySelectorAll(
      'meta[property="og:video"], meta[property="og:video:url"], meta[property="og:video:secure_url"], meta[name="twitter:player:stream"]'
    );
    for (const m of metas) {
      const c = m.getAttribute("content");
      if (c && /^https?:\/\//i.test(c)) {
        emitMedia(c, "video/mp4", "Meta Video", -1);
      }
    }

    const ldScripts = document.querySelectorAll('script[type="application/ld+json"]');
    for (const sc of ldScripts) {
      const txt = sc.textContent || "";
      if (!txt) continue;
      const matches = txt.match(/"contentUrl"\s*:\s*"([^"]+)"/g) || [];
      for (const hit of matches) {
        const u = unescapeJsonUrl(hit.replace(/"contentUrl"\s*:\s*"/, "").replace(/"$/, ""));
        emitMedia(u, "", "Page Video", -1);
      }
    }
  }

  // 3. Scan inline <script> tags for pre-loaded .m3u8/.mpd/.mp4/.webm/.mp3 URLs AND direct non-DRM streamingData
  function scanScripts() {
    const STREAM_RE = /https?:\\?\/\\?\/[^\s"'<>\\)]+?\.(?:m3u8|mpd|mp4|m4v|webm|mp3|m4a)(?:\?[^\s"'<>\\)]*)?/gi;
    const scripts = document.querySelectorAll("script:not([src])");
    for (const sc of scripts) {
      const txt = sc.textContent || "";
      if (txt.length < 20 || txt.length > 1500000) continue;

      // Direct non-DRM YouTube playerResponse streamingData (only direct `url`, never encrypted/DRM)
      if (txt.includes("streamingData") && txt.includes('"formats"')) {
        try {
          const marker = "ytInitialPlayerResponse";
          const idx = txt.indexOf(marker);
          const jsonStart = idx >= 0 ? txt.indexOf("{", idx) : -1;
          if (jsonStart >= 0) {
            const sub = txt.slice(jsonStart);
            const fmtUrlRe = /"url"\s*:\s*"(https:[^"]+videoplayback[^"]+)"[^}]{0,350}/g;
            let fm;
            while ((fm = fmtUrlRe.exec(sub)) !== null) {
              const rawU = unescapeJsonUrl(fm[1]);
              const chunk = fm[0];
              const qm = chunk.match(/"qualityLabel"\s*:\s*"([^"]+)"/);
              const mm = chunk.match(/"mimeType"\s*:\s*"([^";]+)/);
              const cm = chunk.match(/"contentLength"\s*:\s*"(\d+)"/);
              const mime = mm ? unescapeJsonUrl(mm[1]) : "";
              const label = qm ? `${qm[1]} ${mime.includes("audio") ? "Audio" : mime.includes("webm") ? "WebM" : "MP4"}` : (mime.includes("audio") ? "Audio" : "Video");
              emitMedia(rawU, mime, label, cm ? parseInt(cm[1], 10) : -1);
            }
          }
        } catch (_) {}
      }

      // General pre-play embedded stream URLs (.m3u8 / .mpd / .mp4 / .webm / .mp3 / .m4a)
      const normalized = unescapeJsonUrl(txt);
      let m;
      let count = 0;
      STREAM_RE.lastIndex = 0;
      while ((m = STREAM_RE.exec(normalized)) !== null && count < 40) {
        count++;
        const hit = m[0].replace(/[),.;]+$/, "");
        if (!/doubleclick|googlesyndication|adserver|analytics/i.test(hit)) {
          emitMedia(hit, "", "", -1);
        }
      }
    }
  }

  // 4. Scan browser Resource Timing API (catches XHR/fetch media loaded before content script!)
  function scanPerformanceEntries() {
    try {
      const entries = performance.getEntriesByType("resource") || [];
      for (const e of entries) {
        const u = e.name || "";
        if (/\.(m3u8|mpd|mp4|webm|mp3|m4a|ogg|wav|flac)(\?|#|$)/i.test(u) || u.includes("/videoplayback")) {
          emitMedia(u, "", "", e.transferSize > 0 ? e.transferSize : -1);
        }
      }
    } catch (_) {}
  }

  function runFullScan() {
    try { scanMediaTags(); } catch (_) {}
    try { scanMetaAndLdJson(); } catch (_) {}
    try { scanScripts(); } catch (_) {}
    try { scanPerformanceEntries(); } catch (_) {}
  }

  let enabled = true;
  let lastHref = location.href;

  try {
    browser.runtime.sendMessage({ type: "get_config" }).then((cfg) => {
      if (cfg && cfg.cookieBlockerEnabled) injectCookieHider();
      if (cfg && cfg.mediaGrabberEnabled === false) {
        enabled = false;
        return;
      }
      runFullScan();
      setTimeout(runFullScan, 1200);
      setTimeout(runFullScan, 3500);
      // Watch SPA navigation & dynamically added videos/scripts
      const obs = new MutationObserver(() => {
        if (!enabled) return;
        if (location.href !== lastHref) {
          lastHref = location.href;
          sentUrls.clear();
          setTimeout(runFullScan, 800);
        } else {
          scanMediaTags();
        }
      });
      obs.observe(document.documentElement || document, { childList: true, subtree: true });
    }).catch(() => {
      runFullScan();
    });
  } catch (_) {}

  document.addEventListener("DOMContentLoaded", () => { if (enabled) runFullScan(); }, { passive: true });
  window.addEventListener("load", () => { if (enabled) runFullScan(); }, { passive: true });

  // Allow user to trigger an instant Rescan from the Media Grabber sheet
  try {
    browser.runtime.onMessage.addListener((msg) => {
      if (msg && msg.type === "rescan_media") {
        sentUrls.clear();
        runFullScan();
      }
    });
  } catch (_) {}
})();
