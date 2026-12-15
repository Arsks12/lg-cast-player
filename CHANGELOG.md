# Changelog

All notable changes to **LG Cast Player** (Windows & Android) are documented in this file.

---

## [v1.3.0] — 2026-12-15

### Added
- **Native Google Drive (`credentials.json` + OAuth2) on Android:**
  - Added `GoogleDriveClient.kt` supporting user-supplied Google Cloud OAuth `credentials.json` file upload (or JSON/Client ID paste) and browser PKCE loopback sign-in (`http://127.0.0.1:<port>` with automatic `lgcast://oauth-done` return).
  - Supports multi-account persistent `refresh_token` storage, automatic access-token refresh (including mid-stream `401/403` refresh), **My Drive**, **Shared Drives** (Team Drives), **Shared with Me**, shortcut resolution, cross-drive video search, one-tap casting, and folder queueing.
  - Streams `gdrive://<accountId>/<fileId>/<name>` directly through `ConcurrentProxyServer.kt` with 4-connection range fetching, resume memory, and full 10 GB persistent disk caching.

### Changed
- **Minimalist Universal Caster UI Redesign (Android):**
  - Replaced playlist-centric tabs with a clean 3-tab layout (**Cast** | **Drive** | **Settings**) in `bottom_nav_menu.xml`, `activity_main.xml`, `page_watch.xml`, and `page_drive.xml`.
  - Moved the active **Now Playing / Ready to Cast** hero player inline on **Cast**, paired with a 2x2 quick-source grid (**Google Drive**, **Stream URL**, **Local Video**, **Playlists & .m3u**) and a compact **Up Next** queue shown only when items are queued.
  - Moved `.m3u` playlist management into an on-demand `sheet_playlists.xml` bottom sheet and added **Google Drive Accounts** management in `page_settings.xml`.
  - Updated Android version metadata to `versionCode 6` / `versionName 1.3.0` (`android/app/build.gradle`).

### Fixed
- Added `isLocalSeekable` + `streamLocalUnranged` sequential `InputStream` fallback in `ConcurrentProxyServer.kt` for non-seekable `content://` cloud streams, and fixed Settings cache card / Cast utility button layout clipping.

---

## [v1.2.1] — 2026-12-14

### Fixed
- **False `BUFFERING` / Idle Transport State Bug (Android):**
  - Fixed empty/idle playlists and post-stop states showing a phantom `BUFFERING` spinner and red Pause button (`||`) when LG TV reported `LG_TRANSITIONING`, `TRANSITIONING`, or unrelated external playback (`DlnaController.kt`, `MainActivity.kt`, `CastService.kt`, `CastRepository.kt`).
  - Added `manualStopAtMs` 6-second teardown grace window, `trackIsOurs` URI ownership checks, early idle exit when the queue is empty, and explicit idle resets in `closePlaylist`, `updateTabEpisodes`, and `stopPlayback`.
  - Gated `playing` and `buffering` indicators on having an active episode (`ep != null`), and reset the Full Player sheet cleanly to `Nothing Playing` / `00:00:00` when idle.
- **DLNA `UPnP 501` / `701` Play Failures & Auto-Play Stalls (Android & Windows):**
  - Retried transient `501` / `701` / `402` errors across `SetAVTransportURI` and `Play`, added TV `PLAYING` convergence checks and LG webOS SSAP `sendMediaPlay()` fallback, and added automatic TV launch nudges when webOS pauses at `00:00` during initial buffering (`DlnaController.kt`, `playback.py`).
  - Prevented `togglePlayPause` from sending conflicting `Pause` commands while buffering/no track is active (`CastRepository.kt`).
- **Episode Switching Race (`TrackURI` Bouncing):**
  - Replaced unpreempted play launches with monotonically increasing `playGeneration`, cancelled `playJob`, and a 2-hit `TrackURI` confirmation + 15s grace window so stale TV polls never bounce between episodes mid-load (`CastRepository.kt`, `DlnaController.kt`).

### Changed
- **Fast Startup Proxy & Code Consolidation (Android):**
  - Added progressive worker ramp-up and direct single-stream bypass for short initial reads in `ConcurrentProxyServer.kt`, preventing 12-connection startup starvation.
  - Consolidated duplicated dialogs, menus, SSDP workers, DLNA retry/idle state helpers, SSAP launch helpers, and RecyclerView `ViewBinding` across `MainActivity.kt`, `CastRepository.kt`, `DlnaController.kt`, and `ConcurrentProxyServer.kt`.
  - Updated Android version metadata to `versionCode 5` / `versionName 1.2.1` (`android/app/build.gradle`).

---

## [v1.2.0] — 2026-12-14

### Changed
- **Material Design 3 Android UI Redesign:**
  - Replaced the hamburger `DrawerLayout`, top-bar action chip clutter, overflow dump menu, and modal settings dialog with a 3-destination Material 3 `BottomNavigationView` (**Watch**, **Playlists**, **Settings**).
  - **Watch Tab:** Compact top header with active TV & player mode status pill, collapsible search bar, modernized episode queue cards, empty-state action card, and an `ExtendedFloatingActionButton` (`+ Add`) launching the **Add Media** bottom sheet (`Network Stream URL`, `Local Video File(s)`, `Open .m3u Playlist`, `Append .m3u`).
  - **Playlists Tab:** Live local HTTP proxy/DLNA server card, `+ New Playlist` & `Open .m3u` quick actions, playlist switcher cards, and **Recent `.m3u` Files** quick-load list.
  - **Settings Tab:** Full-screen grouped Material 3 preference cards (`TV & Playback`, `Streaming Proxy`, `Offline Disk Cache`, `LG Developer Mode`, `Background & Diagnostics`) with immediate auto-save, live cache storage progress indicator, live Dev Mode session countdown, Battery Optimization status, and a scrollable monospace Activity Log sheet with one-tap Copy.
  - **Docked Mini Player & TV/Mode Sheet:** Elevated floating Mini Player card anchored cleanly above the bottom navigation bar on media tabs (hidden on Settings), plus an integrated **TV & Player Mode** quick-switcher sheet with LG Media Player / Kodi toggles.
  - **Android Version Bump:** Updated `versionCode` to `4` and `versionName` to `1.2.0` in `android/app/build.gradle`.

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
