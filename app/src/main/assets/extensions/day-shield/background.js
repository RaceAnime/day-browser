// Day Shield & Media Grabber — 100% original built-in WebExtension for Day Browser
// Made with love by Great Love Sovereign

const port = browser.runtime.connectNative("day_shield");

let config = {
  adBlockEnabled: true,
  mediaGrabberEnabled: true,
  cookieBlockerEnabled: true
};

// Curated high-signal ad, tracker, telemetry, popup & crypto-miner host list
const BLOCKED_HOSTS = [
  "doubleclick.net", "googlesyndication.com", "googleadservices.com", "google-analytics.com",
  "googletagmanager.com", "googletagservices.com", "adservice.google.com", "pagead2.googlesyndication.com",
  "adnxs.com", "adsrvr.org", "advertising.com", "admob.com", "adsafeprotected.com",
  "amazon-adsystem.com", "criteo.com", "criteo.net", "taboola.com", "outbrain.com",
  "pubmatic.com", "rubiconproject.com", "openx.net", "casalemedia.com", "indexww.com",
  "smartadserver.com", "sharethrough.com", "triplelift.com", "mgid.com", "revcontent.com",
  "popads.net", "popcash.net", "propellerads.com", "adcash.com", "exoclick.com",
  "trafficjunky.com", "juicyads.com", "clickadu.com", "hilltopads.com", "adsterra.com",
  "effectivegatecpm.com", "highperformanceformat.com", "profitabledisplaynetwork.com",
  "scorecardresearch.com", "quantserve.com", "hotjar.com", "mixpanel.com", "amplitude.com",
  "segment.io", "segment.com", "branch.io", "appsflyer.com", "adjust.com",
  "newrelic.com", "nr-data.net", "sentry.io", "bugsnag.com", "clarity.ms",
  "facebook.net", "connect.facebook.net", "analytics.tiktok.com", "ads.tiktok.com",
  "ads-twitter.com", "analytics.twitter.com", "ads.yahoo.com", "gemini.yahoo.com",
  "moatads.com", "serving-sys.com", "zedo.com", "unityads.unity3d.com", "applovin.com",
  "vungle.com", "chartboost.com", "inmobi.com", "ironsrc.com", "supersonicads.com",
  "coinhive.com", "coin-hive.com", "crypto-loot.com", "jsecoin.com", "minero.cc"
];

const MEDIA_EXT_RE = /\.(mp4|m4v|webm|mkv|mov|avi|flv|mp3|m4a|aac|ogg|oga|wav|flac|m3u8|mpd)(\?|#|$)/i;
const AD_PATH_RE = /(\/ads\/|\/adserver|\/pagead|\/popunder|\/doubleclick|\/track\?|\/pixel\?)/i;

const seenMedia = new Set();
let blockedCount = 0;

function extractHost(url) {
  try { return new URL(url).hostname.toLowerCase(); } catch (_) { return ""; }
}

function isBlockedHost(host) {
  if (!host) return false;
  for (let i = 0; i < BLOCKED_HOSTS.length; i++) {
    const b = BLOCKED_HOSTS[i];
    if (host === b || host.endsWith("." + b)) return true;
  }
  return false;
}

function safePost(payload) {
  try { port.postMessage(payload); } catch (_) {}
}

function reportMedia(url, mime, sizeBytes, sourcePage, title) {
  if (!config.mediaGrabberEnabled || !url) return;
  if (!/^https?:\/\//i.test(url)) return;
  if (url.length > 2048) return;
  if (isBlockedHost(extractHost(url))) return;
  if (seenMedia.has(url)) return;
  if (seenMedia.size > 400) seenMedia.clear();
  seenMedia.add(url);
  safePost({
    type: "media",
    url: url,
    mime: mime || "",
    size: Number(sizeBytes) || -1,
    page: sourcePage || "",
    title: title || ""
  });
}

port.onMessage.addListener((msg) => {
  if (!msg || typeof msg !== "object") return;
  if (msg.type === "config") {
    config = {
      adBlockEnabled: Boolean(msg.adBlockEnabled),
      mediaGrabberEnabled: Boolean(msg.mediaGrabberEnabled),
      cookieBlockerEnabled: Boolean(msg.cookieBlockerEnabled)
    };
  } else if (msg.type === "clear_media") {
    seenMedia.clear();
  } else if (msg.type === "reset_stats") {
    blockedCount = 0;
  }
});

// Request-level ad / tracker / popup blocking + fast URL-based media sniffing
browser.webRequest.onBeforeRequest.addListener(
  (details) => {
    const url = details.url || "";
    const host = extractHost(url);

    if (config.adBlockEnabled && details.type !== "main_frame") {
      if (isBlockedHost(host) || (AD_PATH_RE.test(url) && details.type !== "document")) {
        blockedCount++;
        safePost({ type: "blocked", count: blockedCount, host: host });
        return { cancel: true };
      }
    }

    if (config.mediaGrabberEnabled && MEDIA_EXT_RE.test(url)) {
      const m = url.match(MEDIA_EXT_RE);
      const ext = m ? m[1].toLowerCase() : "";
      const guessMime =
        ext === "m3u8" ? "application/vnd.apple.mpegurl" :
        ext === "mpd" ? "application/dash+xml" :
        ["mp3", "m4a", "aac", "ogg", "oga", "wav", "flac"].includes(ext) ? `audio/${ext}` :
        `video/${ext || "mp4"}`;
      reportMedia(url, guessMime, -1, details.originUrl || details.documentUrl || "", "");
    }
    return {};
  },
  { urls: ["http://*/*", "https://*/*"] },
  ["blocking"]
);

// Header-level MIME & Content-Length media sniffing
browser.webRequest.onHeadersReceived.addListener(
  (details) => {
    if (!config.mediaGrabberEnabled || !details.responseHeaders) return;
    let ctype = "";
    let clen = -1;
    for (const h of details.responseHeaders) {
      const n = (h.name || "").toLowerCase();
      if (n === "content-type") ctype = (h.value || "").split(";")[0].trim().toLowerCase();
      else if (n === "content-length") clen = parseInt(h.value || "-1", 10);
    }
    const isMediaMime =
      ctype.startsWith("video/") ||
      ctype.startsWith("audio/") ||
      ctype === "application/vnd.apple.mpegurl" ||
      ctype === "application/x-mpegurl" ||
      ctype === "application/dash+xml";
    if (isMediaMime && (clen === -1 || clen > 30 * 1024 || ctype.includes("mpegurl") || ctype.includes("dash"))) {
      reportMedia(details.url, ctype, clen, details.originUrl || details.documentUrl || "", "");
    }
  },
  { urls: ["http://*/*", "https://*/*"] },
  ["responseHeaders"]
);

// Receive DOM-discovered <video>/<audio> sources & cookie toggle queries from content.js
browser.runtime.onMessage.addListener((msg, sender) => {
  if (!msg || typeof msg !== "object") return;
  if (msg.type === "get_config") {
    return Promise.resolve(config);
  }
  if (msg.type === "dom_media") {
    reportMedia(msg.url, msg.mime || "", -1, (sender && sender.url) || msg.page || "", msg.title || "");
  }
});
