// Day Shield content script: cookie-banner cosmetic suppressor + DOM media scanner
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

  function injectCookieHider() {
    try {
      if (document.getElementById("__day_shield_css__")) return;
      const style = document.createElement("style");
      style.id = "__day_shield_css__";
      style.textContent = COOKIE_CSS;
      (document.head || document.documentElement).appendChild(style);
    } catch (_) {}
  }

  function scanMediaElements() {
    try {
      const title = document.title || "";
      const els = document.querySelectorAll("video, audio, video source, audio source");
      for (const el of els) {
        const src = el.currentSrc || el.getAttribute("src") || "";
        if (src && /^https?:\/\//i.test(src)) {
          browser.runtime.sendMessage({
            type: "dom_media",
            url: src,
            mime: el.getAttribute("type") || (el.tagName.toLowerCase().includes("audio") ? "audio/*" : "video/*"),
            page: location.href,
            title: title
          }).catch(() => {});
        }
      }
    } catch (_) {}
  }

  try {
    browser.runtime.sendMessage({ type: "get_config" }).then((cfg) => {
      if (cfg && cfg.cookieBlockerEnabled) injectCookieHider();
      if (cfg && cfg.mediaGrabberEnabled) {
        scanMediaElements();
        const obs = new MutationObserver(() => scanMediaElements());
        obs.observe(document.documentElement || document, { childList: true, subtree: true });
      }
    }).catch(() => {});
  } catch (_) {}

  document.addEventListener("DOMContentLoaded", () => {
    scanMediaElements();
  }, { passive: true });
})();
