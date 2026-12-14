# Changelog

All notable changes to **LG Cast Player** (Windows & Android) are documented in this file.

---

## [v1.1.1] — 2026-12-14

### Added
- **LG Developer Mode Auto-Renewal (Android & Windows):**
  - Added Developer Mode `sessionToken` storage (accepts raw token, `ResetDevModeSession.dev?sessionToken=...` URL, or `SESSION_TOKEN=...` script snippets) with persistent last-renewed timestamps.
  - Automatically renews the LG Developer Mode session via `https://developer.lge.com/secure/ResetDevModeSession.dev` on app startup and every 24 hours when open in background (`CastRepository.kt`, `CastService.kt`, `main_window.py`).
  - Added live remaining timer verification via `CheckDevModeSession.dev` (displays `Server timer: 999:59:xx` in Settings).
  - Added **Force Renew** and **Sync TV App** buttons in Settings (`dialog_settings.xml`, `dialogs.py`) — **Sync TV App** launches `com.palmdts.devmode` on the TV with `{"extend": true}` over SSAP to refresh the TV's on-screen Developer Mode counter on demand.
- **Android Version Bump:** Updated `versionCode` to `3` and `versionName` to `1.1.1` in `android/app/build.gradle`.

### Fixed
- **CI Reliability (`.github/workflows/ci.yml`, `android/settings.gradle`):**
  - Added Google's Maven Central GCS mirror (`https://maven-central.storage-download.googleapis.com/maven2`) ahead of `mavenCentral()` to eliminate HTTP `429 Too Many Requests` failures on GitHub Actions runners.
  - Added `gradle/actions/setup-gradle@v4` caching and a 3-attempt retry loop for `./gradlew assembleDebug --no-daemon`.

---

## [v1.1.0] — 2026-12-14

### Added
- **Kodi (webOS) Player Mode (Android & Windows):**
  - Added `KodiClient.kt` and `windows/lg_cast/kodi.py` supporting playback via Kodi HTTP JSON-RPC (`:8080/jsonrpc`) alongside native LG Media Player DLNA mode (`Player Mode` toggle chip/dropdown & Settings).
  - Added SSAP auto-launch (`ssap://system.launcher/launch` for `org.xbmc.kodi`) when Kodi is closed, plus `getForegroundAppInfo` fast-fail and visible `Playback Error` alerts if Kodi HTTP remote control isn't enabled.
  - Added live **Audio Track** and **Subtitle Track** pickers (`Player.SetAudioStream` / `Player.SetSubtitle`) and Kodi OSD/D-pad remote actions (`Input.*`).
  - Syncs the active playlist cleanly into Kodi's video playlist (`Playlist.Clear` → `Playlist.Add` → `Player.Open`) and reuses matching queues when switching episodes without duplicating items.
- **10 GB Persistent Reusable Disk Cache (Android):**
  - Added `PersistentStreamCache.kt` (`10.0 GB` default LRU cap, `7 days` default auto-clean retention, `384 MB` customizable forward read-ahead).
  - Indexed `.chk` byte-range files per stream via `ConcurrentSkipListMap` with `readCovering()` (`floorEntry` slice reads) and persistent `meta.json` (`UpstreamMetaCache`), enabling offline random/interval seeks (`+30s`) inside buffered byte ranges without re-downloading.
  - Added cache cap (GB), read-ahead (MB), auto-clean retention selector (`Never` / `1–30 days`), live disk usage readout, and **Clear Cache Now** in Android Settings.
- **Unified Episode-Named Proxy URLs:**
  - Standardized `/pl/<plId>/ep/<idx>/<Title><ext>` URLs across both DLNA (`SetAVTransportURI`, `SetNextAVTransportURI`, `ContentDirectory`) and Kodi mode so clean episode names appear consistently on TV without duplicate `1.mkv` items.

### Fixed
- **Proxy OOM & Socket Stability (Android):** Forced `Protocol.HTTP_1_1` on `OkHttpClient`, bounded concurrent chunk RAM via `globalRamSlots` (`~28 MB` cap), aborted upstream downloads immediately on TV `Broken pipe` disconnects (`ClientDisconnectedException`), and throttled background cache pruning.
- **Keep-Alive & Notification Visibility (Android):** Switched `CastService` to a silent `IMPORTANCE_DEFAULT` foreground channel (`lg_cast_keepalive`) with `VISIBILITY_PUBLIC` and throttled updates so ColorOS/RealmeOS preserves the persistent playback notification while keeping `MediaSession` + background WakeLocks/SSAP auto-reconnect active.
- **UI Layout & Clipping (Android):** Prevented quick-key button text wrapping/clipping in `sheet_tv_remote.xml` and split the main action chips into two balanced non-scrolling rows in `activity_main.xml`.

---

## [v1.0.2] — 2026-12-13

### Fixed
- **Android Movie Playback Stability:** Fixed `OutOfMemoryError` chunk memory leaks and uncaught socket disconnect exceptions during long movie streams in `ConcurrentProxyServer.kt`, and added `android:largeHeap="true"` in `AndroidManifest.xml`.

---

## [v1.0.1] — 2026-12-13

### Fixed
- **Android Stop / Replay Lifecycle:** Reset playback state (`playGeneration`, `loadingEpisode`, `manualStop`) and ensured the `DlnaController` monitor job restarts reliably after tapping **Stop** so replaying an episode tracks timestamps and buffering accurately.

---

## [v1.0.0] — 2026-12-13

### Added
- **Initial Public Release (`LG Cast Player`):**
  - Unified **Windows** (PySide6 GUI, `LG Cast Player.exe`, and `cast_playlist.py` CLI) and **Android** (Kotlin Material 3 + `CastService` WakeLock foreground proxy) apps.
  - Multi-connection HTTP `206` range sliding-window proxy (`aiohttp` / `OkHttp`), live `LG-Cast` UPnP `ContentDirectory` Media Server with GENA `NOTIFY` updates, multi-playlist `.m3u`/`.m3u8` and local video management, Android Mobile Hotspot SoftAP SSDP discovery, per-URL resume position tracking, coalesced seek-hold (`+30s`/`+90s`), and LG webOS SSAP remote / subtitle controls.
  - Automated GitHub Actions release workflow (`.github/workflows/ci.yml`) publishing `LG-Cast-Player-Windows.exe` and `LG-Cast-Player-Android.apk`.
