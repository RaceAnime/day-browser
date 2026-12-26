<p align="center">
  <img src="assets/sovereign-symbol.png" width="88" alt="Great Love Sovereign" />
</p>

<h1 align="center">Day Browser</h1>

<p align="center">
  <strong>Independent Royal Gold Android Browser Powered by Mozilla GeckoView</strong><br/>
  Real Firefox add-ons · Built-in Day Shield · HD YouTube &amp; HLS downloader · Clean VPN-free edition
</p>

<p align="center">
  <a href="https://github.com/RaceAnime/day-browser/releases/latest">
    <img src="https://img.shields.io/github/v/release/RaceAnime/day-browser?color=D4AF37&label=Release&style=flat-square" alt="Latest Release" />
  </a>
  <a href="https://github.com/RaceAnime/day-browser/actions/workflows/build.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/RaceAnime/day-browser/build.yml?branch=main&color=10B981&label=Build&style=flat-square" alt="Build Status" />
  </a>
  <img src="https://img.shields.io/badge/Android-8.0%2B%20(arm64)-1A1200?style=flat-square&logo=android&logoColor=F5C563" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Engine-GeckoView%20136-F5C563?style=flat-square&logo=firefox&logoColor=1A1200" alt="GeckoView 136" />
</p>

---

## Download &amp; Install

1. Open the [**Latest Release (`v2.0.0`)**](https://github.com/RaceAnime/day-browser/releases/latest).
2. Download **`DayBrowser-release.apk`** (`arm64-v8a`, Android 8.0 / API 26+).
3. Open the APK to install (`com.daybrowser.app`). Looking for built-in WireGuard &amp; OpenVPN? Check out **[Day VBrowser](https://github.com/RaceAnime/day-vbrowser)** instead — it installs side-by-side.
4. *(Optional)* Verify integrity against **`SHA256SUMS`** attached to the release.

---

## Key Features

- **Real Firefox Add-ons (`.xpi`):** Install signed WebExtensions directly from `addons.mozilla.org` (uBlock Origin, Dark Reader, Privacy Badger, SponsorBlock, Violentmonkey, and more) or local `.xpi` files — complete with permission review dialogs.
- **Built-in Day Shield &amp; Blockers:** Strict Enhanced Tracking Protection, request-level ad/tracker/crypto-miner blocking, popup suppression, and cosmetic cookie-banner hiding.
- **HD YouTube &amp; Real-Time Media Grabber:** Per-tab isolated detection for `.mp4`, `.webm`, `.mp3`, `.m4a`, `.m3u8` HLS (with master playlist quality expansion &amp; AES-128 decryption), real poster thumbnails, and embedded **NewPipeExtractor** + lossless hardware `MediaMuxer` for **4K / 1440p / 1080p60 / 1080p / 720p / 480p / 360p / Audio M4A**.
- **Ultra-Fast 16x Multi-Threaded Downloader:** Original Kotlin HTTP `Range` downloader with automatic single-stream fallback, pause/resume, retry backoff, Wi-Fi-only toggle, and live speed meter. Saves to `Downloads/DayBrowser`.
- **Privacy &amp; Routing:** Built-in DNS-over-HTTPS (`Cloudflare 1.1.1.1`, `AdGuard DNS`, `Quad9`) and custom HTTP / SOCKS5 / Orbot proxy routing.
- **Royal Gold Sovereign UI:** Royal Gold Dark default theme + Champagne Parchment Light toggle, tabs, private browsing, bookmarks, history, desktop site mode, GitHub shortcut, and in-app update checker.

---

## Tech Stack

| Component | Technology |
| :--- | :--- |
| Language &amp; UI | Kotlin 2.0, Jetpack Compose, Material 3 |
| Browser Engine | Mozilla GeckoView 136 (`arm64-v8a`, MPL-2.0) |
| Stream Extraction | TeamNewPipe `NewPipeExtractor` + Android `MediaMuxer` |
| Build &amp; CI | Gradle 8.10, AGP 8.7, GitHub Actions |

## Building from Source

```bash
git clone https://github.com/RaceAnime/day-browser.git
cd day-browser
gradle assembleRelease
```

Optional GitHub Actions signing secrets: `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.

---

## More Great Love Sovereign Projects

- **[Day VBrowser](https://github.com/RaceAnime/day-vbrowser)** — Dedicated VPN edition with built-in WireGuard, OpenVPN &amp; VPNGate
- **[Code Race](https://github.com/RaceAnime/code-studio)** — Dual-mode Android IDE with offline TinyCC &amp; online compilers
- **[Dayscanner](https://github.com/RaceAnime/dayscanner)** — 100% offline glassmorphic document scanner &amp; PDF suite
- **[DwnRace](https://github.com/RaceAnime/dwnrace)** — Light cyan browser &amp; media downloader

<p align="center">
  <img src="assets/sovereign-symbol.png" width="32" alt="Great Love Sovereign" /><br/>
  <sub>Made with 💕 by <strong>Great Love Sovereign</strong></sub>
</p>
