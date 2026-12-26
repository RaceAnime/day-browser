# Day Browser

> **Great Love Sovereign Edition** — Made with 💕 by Great Love Sovereign

An independent, clean-room Android browser written from scratch in Kotlin + Jetpack Compose and powered by **Mozilla GeckoView** (`arm64-v8a`, MPL-2.0).

## Features
- **Real Firefox Add-ons (`.xpi`)**: Install signed WebExtensions directly from `addons.mozilla.org` (uBlock Origin, Dark Reader, Privacy Badger, SponsorBlock, Violentmonkey, and more) or from local `.xpi` files.
- **Built-in Day Shield & Blockers**: Strict Enhanced Tracking Protection, request-level ad/tracker/crypto-miner blocking, popup suppression, and cookie-banner cosmetic hiding — zero external add-on required.
- **Real-Time Media Grabber**: Built-in WebExtension intercepts direct video/audio streams (`.mp4`, `.webm`, `.mp3`, `.m4a`, `.m3u8` HLS, `.mpd` DASH) and DOM media elements for one-tap download or copy.
- **Ultra-Fast Multi-Threaded Downloader**: Original Kotlin HTTP `Range` downloader (up to **16 parallel connections**), automatic single-stream fallback, pause/resume, retry backoff, HLS `.m3u8` segment merging, Wi-Fi-only toggle, and live speed meter. Saves to `Downloads/DayBrowser`.
- **Privacy & Routing**: Built-in DNS-over-HTTPS (`Cloudflare 1.1.1.1`, `AdGuard DNS`, `Quad9`) and custom HTTP / SOCKS5 / Orbot proxy routing.
- **Modern Sovereign UI**: Royal Gold Dark default theme + Champagne Parchment Light toggle, tabs, private browsing, bookmarks, history, desktop site mode, GitHub link, and in-app update checker.

## Build
GitHub Actions builds and signs `DayBrowser-release.apk` (with `SHA256SUMS`) automatically on pushes and version tags (`v*`).
