<div align="center">
	<h1>LG Cast Player</h1>
	<p>
		<strong>Cast links, playlists, and local videos straight to your LG webOS TV at full speed.</strong><br/>
		Native DLNA/UPnP Media Renderer controller, live <code>LG-Cast</code> Media Server, concurrent HTTP <code>206</code> range proxy &amp; webOS SSAP remote for <strong>Windows</strong> and <strong>Android</strong>.
	</p>
	<p>
		<a href="#why-lg-cast-player">Why?</a> •
		<a href="#features">Features</a> •
		<a href="#how-it-works">How It Works</a> •
		<a href="#install--quick-start">Download &amp; Install</a> •
		<a href="#options-cli--shortcuts">CLI &amp; Options</a> •
		<a href="#technical-architecture">Technical Deep Dive</a> •
		<a href="#repository-layout">Repo Layout</a> •
		<a href="#faq">FAQ</a> •
		<a href="CHANGELOG.md">Changelog</a>
	</p>
</div>

---

## What It Does (In Plain English vs. Under the Hood)

| For Everyday Watching | For Technical / Power Users |
| --- | --- |
| **Streams slow or tokenized links smoothly.** Cloud download links and anime/movie indexes no longer stutter on 1080p/4K HDR MKVs. | **Concurrent HTTP `206` sliding-window proxy.** Probes `HEAD` / `Range: bytes=0-0` once, caches metadata in `UpstreamMetaCache`, and pulls `connections × chunk_mb` byte spans ahead in ordered memory windows. |
| **Your TV plays the video natively — zero transcoding.** HDR, Dolby Vision, HEVC, AC3/EAC3/DTS audio, and embedded PGS/ASS/SRT subtitles stay untouched. | **Lossless DLNA byte pass-through.** Serves raw streams on `/pl/{pl_id}/ep/{idx}{ext}` with `DLNA.ORG_OP=01;DLNA.ORG_CI=0` content-features headers so webOS hardware decoders handle seeking and demuxing directly. |
| **Tap `+30s` three times and jump a full `+1:30`.** Scrubbing and rapid skip buttons never snap back while the TV buffers. | **Coalesced seek-hold state machine.** Accumulates rapid deltas (`skip_by_delta`), debounces `Seek(REL_TIME)` over a `450 ms` timer (`request_seek`), and holds UI position + buffering badge until `GetPositionInfo` confirms the jump. |
| **Pause & resume never restarts from `00:00`.** Toggling Play/Pause while the TV is buffering pauses or resumes reliably. | **Serialized live-state transport lock.** Acquires `_play_pause_lock` / `Mutex`, polls live `GetTransportInfo` + `GetPositionInfo` (`TrackURI`), and only re-issues `SetAVTransportURI` when the TV is genuinely `STOPPED` or `NO_MEDIA_PRESENT`. |
| **Open multiple playlists and see them live on your TV.** Every tab appears immediately inside LG TV's built-in *Media Player* under **LG-Cast**. | **Multi-container UPnP `ContentDirectory:1` + GENA `NOTIFY`.** Advertises folders (`pl-<id>`) via `SSDPAdvertiser` and pushes `SystemUpdateID` / `ContainerUpdateIDs` XML events to subscribed TV renderers on every playlist edit. |
| **Pick up right where you left off.** Remembers your last watched episode and timestamp even after closing the app or turning off the TV. | **Persistent per-URL resume state & auto-seek.** Stores `{rel, dur, ts}` in `%APPDATA%\LG Cast Player\config.json` (Windows) / `lg_cast_state.json` (Android) and waits for `PLAYING` before dispatching `Seek`. |
| **Works over Android Mobile Hotspot too.** Turn on your phone hotspot, connect your LG TV, and cast even with Mobile Data enabled. | **Hotspot SoftAP interface routing.** Filters cellular/VPN interfaces (`rmnet`, `ccmni`, `tun`, `ppp`), prioritizes `ap*`/`swlan*`/`softap*`/`wlan*`, sends multicast + ARP/subnet unicast `M-SEARCH`, and probes `:1686` directly. |
| **Switch audio/subtitle tracks & resize subtitles.** Includes an integrated TV track/D-Pad controller, plus a **Kodi (webOS) Mode** with live audio & subtitle track pickers. | **LG webOS SSAP + Kodi JSON-RPC client.** Connects via `wss://<tv_ip>:3001` / `ws://<tv_ip>:3000` to launch `org.xbmc.kodi` automatically, and controls Kodi `:8080/jsonrpc` (`Playlist.Add`, `Player.Open`, `SetAudioStream`, `SetSubtitle`). |
| **Seek offline without re-downloading.** Buffered video chunks stay reusable across seeks and sessions on Android (`10 GB` cap by default). | **`PersistentStreamCache` + `readCovering` (`ConcurrentSkipListMap`).** Indexes chunks by byte range on disk (`meta.json` + `.chk`), serving arbitrary seek offsets offline while capping hot RAM to `~28 MB`. |

---

## Why `LG Cast Player`?

Smart TV casting tools usually fail in one of two ways: either they hand raw HTTP URLs directly to the TV (which stalls on single-connection servers, rejects tokenized/redirected links, and breaks seeking), or they run heavy `ffmpeg` transcoding that burns CPU/battery and strips HDR and surround audio.

**LG Cast Player** sits in between as a lightweight, zero-transcode **local HTTP-Range booster + UPnP Media Server**:

-   **Multi-connection speed, native TV quality**: Pulls multiple byte ranges concurrently (`aiohttp` on Windows, `OkHttp` on Android) and feeds an unbroken `206 Partial Content` stream to the TV's own hardware decoder.
-   **Built for real-world playlists & binge-watching**: Manage multiple `.m3u` / `.m3u8` tabs, local files, and direct links side by side, with instant search filtering, drag-and-drop (Windows), auto-advance (`SetNextAVTransportURI` + monitor loop), and resume-position badges.
-   **Solves LG webOS quirks**: Handles `LG_TRANSITIONING` states, exposes `X_SetSubtitle` / `X_GetSubtitle`, pairs over webOS SSAP for MKV track switching & subtitle sizing, and keeps Android background streaming alive under `WakeLock` / `WifiLock`.

---

## Features

### Shared Core Capabilities (Windows & Android)
-   **One-click casting for any source**: Direct `http(s)://` video links, tokenized index downloads, `.m3u` / `.m3u8` playlists, and local video files (`.mkv`, `.mp4`, `.m4v`, `.mov`, `.avi`, `.ts`, `.m2ts`, `.webm`).
-   **Concurrent byte-range proxy**: Configurable upstream connection count (`connections`, default `6`) and chunk size (`chunk_mb`, default `2.0 MB`), defaulting local HTTP server port `8765` (falls back to an ephemeral port if busy).
-   **Live `LG-Cast` DLNA Media Server**: Browse all open playlists directly from the LG TV *Media Player* app — updates reflect automatically via UPnP GENA `NOTIFY`.
-   **Auto-play next episode & position memory**: Queues the next track via `SetNextAVTransportURI` and watches `GetTransportInfo` / `GetPositionInfo` every second; auto-clears saved resume position when finished (`rel >= dur - 25s`).
-   **Dual TV Player Modes (LG Media Player & Kodi webOS)**: Cast via built-in DLNA/UPnP *Media Player* **or** switch to **Kodi Mode** (`org.xbmc.kodi`) for SSAP auto-launch, full Kodi playlist queue sync (`Playlist.Clear` / `Playlist.Add` / `Player.Open`), and live audio & subtitle track switching over JSON-RPC.
-   **Unified Episode-Named Proxy URLs**: Both DLNA and Kodi receive consistent `/pl/<pl_id>/ep/<idx>/<Title><ext>` stream URLs so episode names appear cleanly everywhere without duplicate queue entries.
-   **Automatic LG Developer Mode Renewal**: Stores your webOS Developer Mode `sessionToken`, renews automatically on startup/every 24h via `ResetDevModeSession.dev`, displays live server timer (`CheckDevModeSession.dev`), and includes manual **Force Renew** + **Sync TV App** buttons.

### Windows Desktop App (`windows/`)
-   Modern Windows 11 dark PySide6 UI with DWM immersive dark titlebar (`DwmSetWindowAttribute`).
-   Resizable `QSplitter` sidebar, live playlist filter, drag-and-drop `.m3u` or video files, recent playlists menu, inline clickable seek/volume sliders, activity log viewer, and saved window geometry.
-   Includes both the standalone GUI (`LG Cast Player.exe` / `lg_cast_gui.py`) and a full interactive terminal CLI (`cast_playlist.py`).

### Android App (`android/`)
-   Native Kotlin + Material Design 3 UI with a 3-tab bottom navigation bar (**Watch**, **Playlists**, **Settings**), collapsible search bar, `+ Add` media bottom sheet, docked Mini Player, grouped preference cards with live cache gauge, TV/Mode quick switcher, activity log sheet, and SSAP remote sheet.
-   Storage Access Framework (SAF) support for opening `.m3u` playlists and streaming local `content://` videos cleanly over the LAN proxy.
-   **10 GB Persistent Reusable Disk Cache**: Configurable disk cache cap (`10 GB` default), customizable forward read-ahead (`384 MB` default), auto-clean retention (`7 days` default / Never / `1–30 days`), manual Clear Cache, and arbitrary-offset offline seek coverage (`readCovering`).
-   **Persistent `CastService` Keep-Alive**: Foreground service (`lg_cast_keepalive`) holding `PARTIAL_WAKE_LOCK`, `WifiLock`, and `MulticastLock` (`stopWithTask="false"`) — survives app swipes from Recents and shuts down cleanly only from the notification **Stop & Exit** action.

---

### Feature Comparison Matrix

| Capability | Windows (`windows/`) | Android (`android/`) |
| :--- | :---: | :---: |
| **Stack** | Python 3.10+, PySide6, `aiohttp` | Kotlin, Material 3, Coroutines, OkHttp, Gson |
| **SSDP TV Discovery & Manual IP** | ✅ `239.255.255.250:1900` + `:1686` fallback | ✅ Multicast + Unicast + `:1686` concurrent probe |
| **Android Mobile Hotspot (SoftAP)** | Connects over Wi-Fi/LAN | ✅ Prioritizes `ap*`/`swlan*`/`softap*`/`wlan*`, ignores `rmnet` |
| **Concurrent Range Proxy** | ✅ `aiohttp` sliding window (default `6 × 2.0 MB`) | ✅ OkHttp sliding window (default `6 × 2.0 MB`) |
| **Multi-Playlist Manager & Search** | ✅ Resizable sidebar, drag & drop, `.m3u` save/append | ✅ Playlists tab, Recents, collapsible search & SAF pickers |
| **Live TV Folder Sync (GENA `NOTIFY`)** | ✅ Instant refresh in LG Media Player | ✅ Instant refresh in LG Media Player |
| **Seamless Play/Pause (No Restart)** | ✅ `_play_pause_lock` + live `GetTransportInfo` | ✅ `Mutex` + live `GetTransportInfo` |
| **Coalesced Seek (`+30s` × 3 = `+1:30`)** | ✅ `450 ms` debounce + `BUFFERING ◌` badge | ✅ Debounced `requestSeek` + spinner & normalized pills |
| **Last Played Episode & Resume** | ✅ Auto-resume `Seek` (`config.json`) | ✅ Auto-resume `Seek` (`lg_cast_state.json`) |
| **Subtitles ON/OFF & Track Remote** | ✅ `X_SetSubtitle` + `TvRemoteDialog` (SSAP) | ✅ `X_SetSubtitle` + `sheet_tv_remote` (SSAP) |
| **Background WakeLock Survival** | Desktop window lifecycle | ✅ `CpuWakeLock` + `WifiLock` + notification exit |
| **Kodi (webOS) Mode & Queue Sync** | ✅ JSON-RPC `:8080`, SSAP auto-launch & track picker | ✅ JSON-RPC `:8080`, SSAP auto-launch & track picker |
| **LG Developer Mode Auto-Renew** | ✅ 24h auto-renew, timer check & SSAP sync | ✅ 24h auto-renew, timer check & SSAP sync |
| **Persistent Disk Stream Cache** | In-memory sliding window | ✅ `10 GB` default LRU `.chk` cache + offline seek coverage |
| **Standalone Package / CLI** | `LG Cast Player.exe` + `cast_playlist.py` CLI | `app-debug.apk` (`minSdk 24`, `targetSdk 34`) |

---

## How It Works

### 1. For Normal Users (3-Second Mental Model)

Think of **LG Cast Player** as a high-speed turbocharger and smart remote sitting between online video links and your LG TV:

1.  You paste a stream link, open an `.m3u` playlist, or pick a local file in the Windows or Android app.
2.  Instead of sending a raw internet URL that buffers endlessly on the TV, the app spins up a tiny local server (`http://<your-lan-ip>:8765`) and asks the TV to play from there.
3.  Whenever your TV asks for part of the movie (or when you skip forward `+30s`), the local server opens **multiple parallel connections** to the real server in the background and feeds the video smoothly to the TV's hardware player.
4.  Your open playlists also appear directly inside the TV's built-in *Media Player* app under **LG-Cast**.

### 2. Data & Control Flow

```mermaid
flowchart LR
    subgraph App["Windows (PySide6 / CLI)  •  Android (Kotlin Material 3)"]
        UI["Playlist UI & Controls"]
        CTRL["PlaylistController\n(Seek Coalesce • Auto-Next • Resume)"]
        SSDP["SSDP Discover & Advertiser\n(Multicast + Unicast + :1686 Probe)"]
        DMS["UPnP ContentDirectory + GENA\n('LG-Cast' Media Server)"]
        PROXY["Concurrent HTTP Range Proxy\n(aiohttp / OkHttp Parallel Chunks)"]
        SSAP["LG webOS SSAP Remote Client\n(wss://:3001 & ws://:3000)"]
    end

    TV["LG webOS TV\n(DMR :1686 & Media Player)"]
    SRC["Upstream HTTP(S) / Cloud Link / Local Video"]

    UI --> CTRL
    CTRL -- "AVTransport / RenderingControl SOAP" --> TV
    SSDP <-- "M-SEARCH / NOTIFY (Wi-Fi & Hotspot)" --> TV
    TV -- "Browse & GENA SUBSCRIBE / NOTIFY" --> DMS
    TV -- "GET / HEAD (Range: bytes=X-Y)" --> PROXY
    PROXY -- "Multi-connection 206 Prefetch" --> SRC
    SSAP <-- "WebSocket + Pointer Input Socket" --> TV
```

```text
  LG webOS TV Media Player
     │
     ├─ Discovery ◀── SSDP M-SEARCH (239.255.255.250:1900) / Unicast ARP / :1686 probe
     │
     ├─ Browse Folders (optional from TV remote):
     │    └─ POST /dms/control/cds (Browse) ──▶ DIDL-Lite folders ("LG-Cast" -> pl-<id>)
     │    └─ SUBSCRIBE /dms/event/cds       ◀── NOTIFY push on playlist add/edit/close
     │
     ├─ Push Playback & Control:
     │    ├─ SetAVTransportURI ──▶ http://<lan-ip>:8765/pl/<pl_id>/ep/<idx><ext>
     │    ├─ Play / Pause      ──▶ Live GetTransportInfo check before SOAP action
     │    └─ Seek(REL_TIME)    ──▶ 450ms coalesced seek-hold until TV confirms new offset
     │
     └─ Stream Bytes:
          └─ GET /pl/<pl_id>/ep/<idx><ext> [Range: bytes=start-end]
               ├─ Local file ────────────────▶ Direct chunked disk read / SAF ContentResolver
               ├─ No Range (200-only) ───────▶ Single streamed pass-through
               └─ Accepts Range ─────────────▶ Parallel sliding-window chunks (N × chunk_mb)
                                                └─ Ordered write + DLNA.ORG_OP=01 headers
```

---

## Install & Quick Start

### Prebuilt Downloads (Recommended)
Grab ready-to-run binaries directly from **[GitHub Releases](https://github.com/Arsks12/lg-cast-player/releases/latest)** (no Python, JDK, or GitHub login required):
-   **Windows:** `LG-Cast-Player-Windows.exe` — double-click to launch.
-   **Android:** `LG-Cast-Player-Android.apk` — install directly on Android 7.0+ (allow *Install unknown apps* if prompted).

---

### 1. Windows (`windows/`)

#### Option A — Prebuilt `.exe` or Local Build
Download `LG-Cast-Player-Windows.exe` from **[GitHub Releases](https://github.com/Arsks12/lg-cast-player/releases/latest)**, or compile it locally from source:

```powershell
./windows/build_exe.ps1
```

Outputs `LG Cast Player.exe` at the repository root (and `dist/LG Cast Player.exe`). Launch it directly — drag and drop `.m3u` files or local videos onto the window to begin casting.

#### Option B — Run from Python (GUI or CLI)
Requires **Python 3.10+** and dependencies from [`windows/requirements.txt`](windows/requirements.txt) (`aiohttp`, `PySide6`, `pyinstaller`):

```powershell
cd windows
pip install -r requirements.txt

# Launch Desktop GUI:
python lg_cast_gui.py

# Optional: pass a playlist, video file, or URL on startup:
python lg_cast_gui.py "D:\Videos\playlist.m3u"
```

Run headless or terminal interactive casting via CLI:

```powershell
# Cast an M3U playlist starting at episode 1:
python windows/cast_playlist.py "path/to/playlist.m3u" --start 1

# Cast a single direct or tokenized URL with 8 concurrent connections:
python windows/cast_playlist.py "https://example.com/movie.mkv" --connections 8 --chunk-mb 2

# Serve playlists to LG TV Media Player without auto-pushing:
python windows/cast_playlist.py "path/to/playlist.m3u" --serve-only
```

---

### 2. Android (`android/`)

#### Prerequisites
-   **JDK 17**
-   **Android SDK (API 34)** configured in `android/local.properties` (`sdk.dir=...`) or `ANDROID_HOME`

#### Download APK or Build from Source
Download `LG-Cast-Player-Android.apk` directly from **[GitHub Releases](https://github.com/Arsks12/lg-cast-player/releases/latest)**, or build locally from `android/`:

```powershell
cd android
.\gradlew.bat assembleDebug --no-daemon
```

The APK is written to `android/app/build/outputs/apk/debug/app-debug.apk`. Install over USB/Wi-Fi ADB:

```powershell
adb install -r android\app\build\outputs\apk\debug\app-debug.apk
```

---

## Options, CLI & Shortcuts

### CLI Options (`windows/cast_playlist.py` / `lg_cast.cli`)

| Option | Type / Default | What It Controls |
| --- | --- | --- |
| `target` | Required string | Path to `.m3u` playlist, local video file, or `http(s)://` stream URL. |
| `--title` | `None` | Custom episode title when casting a single URL or local file. |
| `--start` | `1` | 1-based episode index to start playing first. |
| `--tv-ip` | `None` | Direct LG TV IP address (skips SSDP scan ambiguity when multiple TVs exist). |
| `--port` | `8765` | Local HTTP/DLNA proxy port (automatically falls back to an available ephemeral port if in use). |
| `--connections` | `6` | Concurrent upstream `Range` connections opened per large segment (`1`–`16` in GUI). |
| `--chunk-mb` | `2.0` | Chunk size in megabytes per parallel range worker (`0.5`–`16.0` MB in GUI). |
| `--no-autoplay` | Flag | Disable `SetNextAVTransportURI` pre-queuing and automatic next-episode advance. |
| `--serve-only` | Flag | Start only the `LG-Cast` DLNA Media Server so you can browse/play from TV Media Player directly. |
| `--list` | Flag | Print parsed playlist episodes and exit. |

### Interactive CLI Commands (`lg-cast>` prompt)

| Command | Aliases | Action |
| --- | --- | --- |
| `play <#>` | — | Push and play episode number `<#>` on the connected TV. |
| `next` / `prev` | `n` / `p` | Jump to the next or previous episode in the playlist. |
| `pause` / `resume` | `pause` / `r` | Pause or resume active playback on the TV. |
| `stop` | — | Stop TV playback. |
| `seek <time>` | — | Seek using seconds (`90`), `MM:SS` (`01:30`), or `HH:MM:SS` (`01:05:30`). |
| `sub <on\|off>` | — | Toggle TV DLNA subtitles via `X_SetSubtitle`. |
| `status` | `s` | Print live TV transport state, current position, and duration. |
| `list [keyword]` | `ls [keyword]` | List matching episode numbers and titles. |
| `quit` | `q`, `exit` | Stop monitor & shutdown the local DLNA/HTTP server cleanly. |

### Windows Desktop Shortcuts

| Shortcut | Action |
| --- | --- |
| `Space` | Play / Pause (with live TV state check) |
| `Ctrl+U` | Open Network URL dialog |
| `Ctrl+O` | Open Local Video File(s) |
| `Ctrl+L` | Open `.m3u` / `.m3u8` Playlist(s) |
| `Ctrl+S` | Save Active Playlist as `.m3u` |
| `Ctrl+N` | Create New Empty Playlist |
| `Ctrl+G` | Jump to Time (`seconds`, `MM:SS`, or `HH:MM:SS`) |
| `Delete` | Remove selected playlist item(s) |

---

## Technical Architecture

### 1. SSDP Discovery & Android Mobile Hotspot Routing

On normal Wi-Fi LANs, `discover_renderers` (`windows/lg_cast/dlna.py`) broadcasts `M-SEARCH` (`ST: urn:schemas-upnp-org:device:MediaRenderer:1`) to `239.255.255.250:1900` and parses `AVTransport:1` / `RenderingControl:1` `controlURL` endpoints from the XML device descriptor.

On Android Mobile Hotspot (SoftAP) with Mobile Data active, Android's default socket route points to cellular (`rmnet`) and SoftAP often drops UDP multicast:
-   `NetworkUtils.getLanInterfaces()` (`android/.../NetworkUtils.kt`) strips virtual/cellular/VPN interfaces (`rmnet`, `ccmni`, `pdp`, `tun`, `ppp`, `dummy`, `clat`, `lo`) and prioritizes `ap`, `swlan`, `softap`, `wlan`, `wifi`, `p2p`, `eth`, `rndis`.
-   `SsdpDiscovery.discoverRenderers()` (`android/.../DlnaController.kt`) spawns per-interface workers combining:
    1. Interface-pinned `MulticastSocket` `M-SEARCH` packets (`239.255.255.250:1900`),
    2. Unicast UDP `M-SEARCH` packets targeting ARP neighbors (`/proc/net/arp`) and `/24` subnet hosts, and
    3. Direct concurrent HTTP probing on LG's DMR descriptor port `:1686`.

### 2. Concurrent Sliding-Window HTTP-Range Proxy

Inside `UpstreamMetaCache` and `ConcurrentProxyApp` (`windows/lg_cast/proxy.py`) / `ConcurrentProxyServer` (`android/.../ConcurrentProxyServer.kt`):
-   **Upstream probe**: Issues an initial `Range: bytes=0-0` GET (with redirect following and fallback `HEAD`) to capture `final_url`, total byte length (`Content-Range: .../<total>`), `Accept-Ranges`, `Content-Disposition` filename, and MIME type.
-   **Ordered concurrent streaming**: For large range spans (`length > chunk_bytes`), splits `[start, end]` into `chunk_mb` slices (default `2.0 MB`) executed concurrently across `connections` asyncio tasks / Kotlin workers. Chunks are yielded strictly in sequence (`next_to_write`) using bounded window backpressure (`asyncio.Condition` / semaphore) so RAM stays capped while slow single streams scale out.
-   **Transparent fallbacks**: Local disk files (`is_local_source`), `content://` SAF URIs, small header probes, and non-range HTTP `200` upstreams automatically route through direct chunked streaming (`_stream_local_file` / `_stream_single`) without redundant requests.

### 3. Multi-Playlist `LG-Cast` Media Server & GENA Live Sync

-   `SSDPAdvertiser` (`windows/lg_cast/media_server.py` / `MediaServerManager.kt`) announces `urn:schemas-upnp-org:device:MediaServer:1` alongside `ContentDirectory:1` and `ConnectionManager:1`.
-   Object `0` lists each playlist tab (`pl-<pl_id>`) as an `object.container.storageFolder`; browsing a playlist container returns numbered `object.item.videoItem` entries pointing back to the concurrent proxy (`/pl/{pl_id}/ep/{idx}{ext}`).
-   Whenever a playlist tab is added, renamed, reordered, closed, or edited, `system_update_id` increments and `notify_cds_change()` sends UPnP **GENA `NOTIFY`** (`upnp:propchange`) callbacks containing updated `SystemUpdateID` and `ContainerUpdateIDs` to all subscribed TV listeners (`/dms/event/cds`).

### 4. Coalesced Seek-Hold & Play/Pause State Machine

DLNA TVs commonly report `TRANSITIONING` or `LG_TRANSITIONING` for 2–5 seconds during initial buffering or after a `Seek` command, while temporarily returning the *previous* `RelTime`. Both apps solve this identically:
-   **Seek coalescing (`skip_by_delta` + `request_seek`)**: Each `+30s` / `-30s` / `+90s` tap adds to the pending target (`_seek_hold_target`), emits an immediate optimistic snapshot with `is_buffering = True` (`BUFFERING ◌` pill), and resets a `450 ms` debounce timer so 3 rapid `+30s` taps issue **one** `Seek(REL_TIME)` for `+01:30`. UI progress stays anchored at the target up to `18s` until the TV reports position movement matching the jump (`abs(tv_rel - target) <= 6`).
-   **Play/Pause mutex (`_play_pause_lock`)**: Before dispatching `Pause` or `Play`, polls live `GetTransportInfo` + `GetPositionInfo` (`TrackURI`). If the TV is `TRANSITIONING` with an active track loaded, uses `_desired_playing` to toggle cleanly between `Pause` and `Play` instead of restarting from `00:00`.

### 5. LG webOS SSAP Remote & Background WakeLock Service

-   **LG webOS API gap**: Inspecting LG webOS DMR descriptors on `:1686` confirms UPnP exposes `X_GetSubtitle` and `X_SetSubtitle` (`ON`/`OFF`) plus `X_LG_Seek`, **but no UPnP action exists** to switch MKV audio tracks, pick another subtitle track, or resize subtitles.
-   **SSAP workaround**: `WebOsSsapClient` (`windows/lg_cast/ssap.py`) / `LgWebOsSsapClient` (`android/.../LgWebOsSsapClient.kt`) pairs over `wss://<tv_ip>:3001` (with `ws://<tv_ip>:3000` fallback), caches the granted `client-key` per TV IP, opens the Pointer Input socket, and exposes **Open TV SUB / Track Bar (`DOWN`)**, D-Pad controls, and direct webOS caption-size settings (requires *Settings → Connection → LG Connect Apps* enabled on the TV).
-   **Android WakeLock survival (`CastService.kt`)**: Runs as a `START_STICKY` foreground service (`mediaPlayback`) holding CPU `PARTIAL_WAKE_LOCK`, `WIFI_MODE_FULL_HIGH_PERF` `WifiLock`, and `MulticastLock`, with `android:stopWithTask="false"` so swiping the app from Recents does not interrupt playback; only **Stop & Exit** in the notification tears down locks and stops the proxy.

### 6. Internal HTTP / UPnP Endpoints

Served locally by both Windows and Android proxy servers on port `8765` (or fallback ephemeral port):

| Endpoint | Method | Purpose |
| --- | --- | --- |
| `/dms/device.xml` | `GET`, `HEAD` | UPnP `MediaServer:1` root device XML descriptor (`LG-Cast`). |
| `/dms/cds.xml` / `/dms/cms.xml` | `GET`, `HEAD` | UPnP `ContentDirectory:1` & `ConnectionManager:1` SCPD service definitions. |
| `/dms/control/cds` | `POST` | SOAP actions for `Browse`, `GetSearchCapabilities`, `GetSortCapabilities`, `GetSystemUpdateID`. |
| `/dms/control/cms` | `POST` | SOAP actions for `GetProtocolInfo`, `GetCurrentConnectionIDs`, `GetCurrentConnectionInfo`. |
| `/dms/event/{svc}` | `SUBSCRIBE`, `UNSUBSCRIBE` | Registers TV event callback URLs and pushes GENA `NOTIFY` updates on playlist changes. |
| `/pl/{pl_id}/ep/{idx}{ext}` | `GET`, `HEAD` | Multi-playlist stream endpoint supporting `206 Partial Content`, `416`, local files, and concurrent `Range` prefetch. |
| `/ep/{idx}{ext}` | `GET`, `HEAD` | Legacy / single-playlist stream alias resolving against the active playlist. |

### 7. Configuration & Resume State Storage

-   **Windows**: `%APPDATA%\LG Cast Player\config.json` (defined in `windows/lg_cast/gui/theme.py`).
-   **Android**: App internal files directory `lg_cast_state.json` (defined in `android/.../CastRepository.kt`).

<details>
<summary>Example Windows <code>config.json</code> persistence schema</summary>

```json
{
  "connections": 6,
  "chunk_mb": 2.0,
  "autoplay": true,
  "last_tv_ip": "192.168.1.50",
  "ssap_keys": {
    "192.168.1.50": "a1b2c3d4e5f6..."
  },
  "last_pl_idx": 0,
  "last_ep_idx": 12,
  "positions": {
    "https://example.com/Episode.13.1080p.mkv": {
      "rel": 842,
      "dur": 1440,
      "ts": 1765640120.5
    }
  },
  "recent_playlists": ["D:\\Playlists\\Series.m3u"],
  "open_playlists": ["D:\\Playlists\\Series.m3u"],
  "saved_tabs": [],
  "geometry": [120, 80, 1160, 720],
  "splitter": [270, 850]
}
```

</details>

---

## Repository Layout

```text
.
├── .github/
│   ├── pull_request_template.md    # Standard PR checklist for Windows & Android changes
│   └── workflows/
│       └── ci.yml                  # CI verification for Windows EXE & Android Debug APK
├── windows/
│   ├── lg_cast/                    # Modular Python package (backend + Qt GUI)
│   │   ├── __init__.py             # Public backend package exports
│   │   ├── models.py               # Episode/DLNA/DMS dataclasses, M3U I/O, DIDL-Lite XML & helpers
│   │   ├── dlna.py                 # SSDP discovery & DLNA SOAP AVTransport/RenderingControl client
│   │   ├── media_server.py         # ContentDirectory/ConnectionManager SCPD XML & SSDP advertiser
│   │   ├── proxy.py                # Concurrent aiohttp Range proxy, local DMS & GENA NOTIFY server
│   │   ├── playback.py             # PlaylistController, coalesced seek-hold & TV monitor loop
│   │   ├── ssap.py                 # webOS SSAP WebSocket & pointer-input remote client
│   │   ├── cli.py                  # Interactive CLI runner & argparse entrypoint
│   │   └── gui/
│   │       ├── __init__.py         # GUI package exports
│   │       ├── theme.py            # Windows 11 dark QSS theme, DWM dark titlebar & config I/O
│   │       ├── widgets.py          # Crisp QPainter icons, ClickableSlider, ElidedLabel & signals
│   │       ├── dialogs.py          # URLDialog, SettingsDialog, LogDialog & TvRemoteDialog
│   │       └── main_window.py      # LGCastWindow desktop UI & playback/playlist orchestration
│   ├── cast_playlist.py            # Thin CLI entrypoint (wraps lg_cast.cli)
│   ├── lg_cast_gui.py              # Thin GUI entrypoint (wraps lg_cast.gui)
│   ├── app_icon.ico                # Application icon bundled into LG Cast Player.exe
│   ├── requirements.txt            # Python runtime & PyInstaller dependencies
│   └── build_exe.ps1               # PyInstaller build script -> dist/ & LG Cast Player.exe
├── android/
│   ├── app/src/main/java/com/lgcast/player/
│   │   ├── MainActivity.kt         # Material 3 3-tab UI, Settings cards, TV picker & player sheets
│   │   ├── CastRepository.kt       # App state, playlist/position persistence, transport & SSAP glue
│   │   ├── CastService.kt          # Foreground service (CpuWakeLock + WifiLock + MulticastLock)
│   │   ├── DlnaController.kt       # SSDP discovery, SOAP client, seek-hold & resume controller
│   │   ├── ConcurrentProxyServer.kt# Parallel HTTP Range streaming & DMS/GENA server
│   │   ├── MediaServerManager.kt   # ContentDirectory DIDL-Lite XML & multi-interface SSDP advertiser
│   │   ├── LgWebOsSsapClient.kt    # webOS SSAP WebSocket + Pointer Input socket client
│   │   ├── NetworkUtils.kt         # Hotspot SoftAP / Wi-Fi interface selection & ARP/subnet helpers
│   │   └── Models.kt               # Data classes & M3U / time / URI helpers
│   ├── build.gradle
│   └── gradlew / gradlew.bat
├── .gitignore
├── CHANGELOG.md
├── CONTRIBUTING.md
├── LICENSE
└── README.md
```

---

## Verification & Contributing

### Verify Windows Package & Build

```powershell
# Compile-check every Python module recursively
Get-ChildItem windows -Recurse -Filter *.py | ForEach-Object { python -m py_compile $_.FullName; if ($LASTEXITCODE -ne 0) { exit 1 } }

# Verify package & entrypoint imports + CLI help
python -c "import sys; sys.path.insert(0, 'windows'); import cast_playlist, lg_cast, lg_cast.cli, lg_cast.gui, lg_cast_gui; print('IMPORTS_OK')"
python windows/cast_playlist.py --help

# Build standalone Windows executable
./windows/build_exe.ps1
```

### Verify Android Build

```powershell
cd android
.\gradlew.bat assembleDebug --no-daemon
```

See [CONTRIBUTING.md](CONTRIBUTING.md) and [`.github/pull_request_template.md`](.github/pull_request_template.md) before opening a pull request. Never commit personal `.m3u` playlists, binaries (`*.exe`, `*.apk`), or local keystore/SDK configs (`local.properties`).

---

## FAQ

#### Why does casting route URLs through a local proxy instead of sending the link straight to the TV?

LG TVs open only a single HTTP connection and often choke, time out, or fail mid-seek on throttled index links, Google Drive-style gateways, or tokenized redirects. Routing through `ConcurrentProxyApp` / `ConcurrentProxyServer` resolves redirects once and downloads **multiple `206` byte-range chunks in parallel**, keeping playback smooth and allowing instant random seeks without transcoding.

#### Does this work if my LG TV is connected to my Android phone's Mobile Hotspot?

Yes. Even when Mobile Data is active (`rmnet` default route), the Android app detects `ap*` / `swlan*` / `softap*` interfaces, reads `/proc/net/arp`, broadcasts interface-bound SSDP packets, and falls back to unicast SSDP and direct `:1686` HTTP probing so the TV appears automatically.

#### Why do Track Switch and Subtitle Size require LG webOS SSAP pairing?

LG TVs implement DLNA UPnP `RenderingControl:1` with only `X_SetSubtitle` (`ON`/`OFF`) — webOS does not expose audio-stream index or subtitle-font settings over UPnP SOAP. Enabling **LG Connect Apps** on your TV lets the built-in **Tracks / Sub** remote open webOS Media Player's native track/subtitle bar cleanly over `wss://<tv_ip>:3001`.

#### Why does the Android app keep running after I swipe it away from Recents?

Because closing an active DLNA HTTP proxy from Android Recents would immediately kill the stream your TV is watching. `CastService` holds CPU/Wi-Fi WakeLocks with `stopWithTask="false"` by design — tap **Stop & Exit** on the persistent playback notification when you want to shut down the proxy and release locks completely.

#### Why is `LG Cast Player.exe` unable to overwrite the root EXE during rebuilds sometimes?

If you already have `LG Cast Player.exe` running from the repository root while executing `./windows/build_exe.ps1`, Windows locks the executable file on disk. The script still builds the updated binary in `dist\LG Cast Player.exe`; close the running window and re-run (or copy from `dist/`) to update the root file.

---

## Changelog

See [CHANGELOG.md](CHANGELOG.md) for full release notes across `v1.0.0` – `v1.2.0`.

---

## License

MIT License — see [LICENSE](LICENSE).
