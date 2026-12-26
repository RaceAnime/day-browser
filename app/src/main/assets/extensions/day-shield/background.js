// Day Shield & Deep Media Grabber — 100% original WebExtension for Day Browser
// Made with love by Great Love Sovereign

let port = null;
let reconnectTimer = null;

function connectNativePort() {
  if (port) return;
  try {
    port = browser.runtime.connectNative("day_shield");
    port.onMessage.addListener(handleNativeCommand);
    port.onDisconnect.addListener(() => {
      port = null;
      clearTimeout(reconnectTimer);
      reconnectTimer = setTimeout(connectNativePort, 1500);
    });
  } catch (_) {
    port = null;
    clearTimeout(reconnectTimer);
    reconnectTimer = setTimeout(connectNativePort, 1500);
  }
}

connectNativePort();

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

// Known itag -> friendly quality labels for direct videoplayback streams
const ITAG_LABELS = {
  "18": "360p MP4",
  "22": "720p MP4",
  "37": "1080p MP4",
  "133": "240p Video",
  "134": "360p Video",
  "135": "480p Video",
  "136": "720p Video",
  "137": "1080p Video",
  "139": "48k Audio M4A",
  "140": "128k Audio M4A",
  "141": "256k Audio M4A",
  "242": "240p WebM",
  "243": "360p WebM",
  "244": "480p WebM",
  "247": "720p WebM",
  "248": "1080p WebM",
  "249": "Audio WebM",
  "250": "Audio WebM",
  "251": "HQ Audio WebM",
  "395": "240p AV1",
  "396": "360p AV1",
  "397": "480p AV1",
  "398": "720p AV1",
  "399": "1080p AV1"
};

const seenMedia = new Map(); // url -> { size, label }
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
  try {
    if (port) {
      port.postMessage(payload);
      return;
    }
  } catch (_) {
    port = null;
  }
  // One-shot fallback so zero media/blocker messages are ever lost during cold boot
  try {
    browser.runtime.sendNativeMessage("day_shield", payload).catch(() => {});
  } catch (_) {}
  connectNativePort();
}

function normalizeStreamUrl(rawUrl) {
  try {
    const u = new URL(rawUrl);
    if (u.pathname.includes("/videoplayback")) {
      // Strip byte-range / streaming chunk parameters so downloads get the full stream
      ["range", "rbuf", "rn", "alr", "ump", "srfvp"].forEach((k) => u.searchParams.delete(k));
      return u.toString();
    }
    return rawUrl;
  } catch (_) {
    return rawUrl;
  }
}

function deriveStreamInfo(url, mime, sizeBytes, explicitLabel) {
  let label = explicitLabel || "";
  let size = Number(sizeBytes) || -1;
  let finalMime = mime || "";
  try {
    const u = new URL(url);
    if (u.pathname.includes("/videoplayback")) {
      const m = u.searchParams.get("mime") || "";
      const itag = u.searchParams.get("itag") || "";
      const clen = parseInt(u.searchParams.get("clen") || "-1", 10);
      if (m) finalMime = decodeURIComponent(m).split(";")[0].trim();
      if (clen > 0 && size <= 0) size = clen;
      if (!label && ITAG_LABELS[itag]) label = ITAG_LABELS[itag];
      if (!label) {
        if (finalMime.startsWith("audio/")) label = "Audio Stream";
        else if (finalMime.startsWith("video/")) label = "Video Stream";
      }
    }
  } catch (_) {}
  return { mime: finalMime, size, label };
}

function reportMedia(rawUrl, mime, sizeBytes, sourcePage, title, explicitLabel) {
  if (!config.mediaGrabberEnabled || !rawUrl) return;
  if (!/^https?:\/\//i.test(rawUrl)) return;
  if (rawUrl.length > 4096) return;
  if (isBlockedHost(extractHost(rawUrl))) return;

  const url = normalizeStreamUrl(rawUrl);
  // Ignore tiny segment files when not playlists/direct media
  if (/\.(ts|m4s|key)(\?|#|$)/i.test(url)) return;

  const info = deriveStreamInfo(url, mime, sizeBytes, explicitLabel);
  const prev = seenMedia.get(url);
  if (prev && (info.size <= prev.size || info.size < 0) && (!info.label || prev.label)) {
    return;
  }
  if (seenMedia.size > 500) seenMedia.clear();
  seenMedia.set(url, { size: info.size, label: info.label });

  safePost({
    type: "media",
    url: url,
    mime: info.mime,
    size: info.size,
    page: sourcePage || "",
    title: title || "",
    label: info.label
  });
}

function handleNativeCommand(msg) {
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
  } else if (msg.type === "rescan") {
    browser.tabs.query({ active: true }).then((tabs) => {
      for (const tab of tabs) {
        if (tab.id != null) {
          browser.tabs.sendMessage(tab.id, { type: "rescan_media" }).catch(() => {});
        }
      }
    }).catch(() => {});
  }
}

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

    if (config.mediaGrabberEnabled) {
      if (url.includes("/videoplayback") || url.includes("googlevideo.com/")) {
        reportMedia(url, "", -1, details.originUrl || details.documentUrl || "", "", "");
      } else if (MEDIA_EXT_RE.test(url)) {
        const m = url.match(MEDIA_EXT_RE);
        const ext = m ? m[1].toLowerCase() : "";
        const guessMime =
          ext === "m3u8" ? "application/vnd.apple.mpegurl" :
          ext === "mpd" ? "application/dash+xml" :
          ["mp3", "m4a", "aac", "ogg", "oga", "wav", "flac"].includes(ext) ? `audio/${ext}` :
          `video/${ext || "mp4"}`;
        reportMedia(url, guessMime, -1, details.originUrl || details.documentUrl || "", "", ext.toUpperCase());
      }
    }
    return {};
  },
  { urls: ["http://*/*", "https://*/*"] },
  ["blocking"]
);

// Header-level MIME, Content-Length & Content-Range media sniffing (catches extension-less CDN URLs!)
browser.webRequest.onHeadersReceived.addListener(
  (details) => {
    if (!config.mediaGrabberEnabled || !details.responseHeaders) return;
    let ctype = "";
    let clen = -1;
    let crangeTotal = -1;
    let isAttachment = false;
    for (const h of details.responseHeaders) {
      const n = (h.name || "").toLowerCase();
      const v = h.value || "";
      if (n === "content-type") ctype = v.split(";")[0].trim().toLowerCase();
      else if (n === "content-length") clen = parseInt(v, 10);
      else if (n === "content-range") {
        const slash = v.lastIndexOf("/");
        if (slash >= 0) crangeTotal = parseInt(v.slice(slash + 1), 10);
      } else if (n === "content-disposition" && v.toLowerCase().includes("attachment")) {
        isAttachment = true;
      }
    }
    const finalSize = crangeTotal > 0 ? crangeTotal : clen;
    const isMediaMime =
      ctype.startsWith("video/") ||
      ctype.startsWith("audio/") ||
      ctype === "application/vnd.apple.mpegurl" ||
      ctype === "application/x-mpegurl" ||
      ctype === "application/dash+xml" ||
      ((ctype === "application/octet-stream" || ctype === "binary/octet-stream") &&
        (crangeTotal > 50 * 1024 || isAttachment) &&
        MEDIA_EXT_RE.test(details.url || ""));

    if (isMediaMime && (finalSize === -1 || finalSize > 30 * 1024 || ctype.includes("mpegurl") || ctype.includes("dash"))) {
      reportMedia(details.url, ctype, finalSize, details.originUrl || details.documentUrl || "", "", "");
    }
  },
  { urls: ["http://*/*", "https://*/*"] },
  ["responseHeaders"]
);

// Receive pre-play DOM & script-discovered media sources from content.js
browser.runtime.onMessage.addListener((msg, sender) => {
  if (!msg || typeof msg !== "object") return;
  if (msg.type === "get_config") {
    return Promise.resolve(config);
  }
  if (msg.type === "dom_media") {
    reportMedia(
      msg.url,
      msg.mime || "",
      msg.size || -1,
      (sender && sender.url) || msg.page || "",
      msg.title || "",
      msg.label || ""
    );
  }
});
