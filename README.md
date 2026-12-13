# LG Cast Player

**A high-speed DLNA/UPnP media caster, multi-playlist DLNA Media Server, concurrent HTTP-Range streaming proxy, and webOS TV remote controller — built natively for both Windows and Android.**

Cast direct network stream URLs, tokenized download links, `.m3u` / `.m3u8` playlists, and local video files straight to **LG webOS Smart TVs** — with full seeking, rapid `+30s` skip stacking, auto-play next episode, resume-position memory, Hotspot SoftAP support, and TV subtitle/audio menu control via LG webOS SSAP.

---

## Architecture Overview

```mermaid
flowchart LR
    subgraph App["Windows (PySide6) / Android (Kotlin Material 3)"]
        UI["Playlist Manager & Player UI"]
        CTRL["Playback Controller\n(Seek Coalesce • Auto-Next • Resume)"]
        SSDP["SSDP Discover & Advertiser\n(Multicast + Unicast + :1686 Probe)"]
        DMS["UPnP ContentDirectory + GENA\n('LG-Cast' Media Server)"]
        PROXY["Concurrent HTTP Range Proxy\n(aiohttp / OkHttp Parallel Chunks)"]
        SSAP["LG webOS SSAP Remote Client\n(wss://:3001 & ws://:3000)"]
    end

    TV["LG webOS TV\n(DMR :1686 & Media Player)"]
    SRC["Upstream Stream / Cloud Link / Local File"]

    UI --> CTRL
    CTRL -- "AVTransport / RenderingControl SOAP" --> TV
    SSDP <-- "M-SEARCH / NOTIFY (Wi-Fi & Hotspot)" --> TV
    TV -- "Browse & Live Refresh (GENA NOTIFY)" --> DMS
    TV -- "HTTP GET Range: bytes=X-Y" --> PROXY
    PROXY -- "Multi-connection Range Prefetch" --> SRC
    SSAP <-- "Pointer Input Socket (SUB / Audio Menu)" --> TV
```

### Why a Local Concurrent Proxy?
1. **Fixes slow single-connection servers & tokenized URLs:** Cloud/index links often cap single HTTP streams or expire/drop connections; the proxy resolves redirects, probes size/range support (`HEAD` / `Range: bytes=0-0`), and fetches **4–16 parallel byte-range chunks** ahead in memory so 1080p/4K HDR MKVs seek smoothly without stalling on the TV.
2. **Full TV native playback:** Your TV's own hardware decoder still handles video (HDR/Dolby Vision, MKV, AAC/AC3/EAC3/DTS, embedded PGS/ASS/SRT subtitles) — **no PC/phone video transcoding**.
3. **Live `LG-Cast` Media Server on TV:** Exposes every open playlist tab as a browsable folder inside LG TV's built-in **Media Player**, automatically pushing UPnP **GENA `NOTIFY`** events whenever you add, edit, reorder, or close a playlist.

---

## Feature Matrix

| Capability | Windows (`windows/`) | Android (`android/`) |
| :--- | :---: | :---: |
| **Stack** | Python 3.10+, PySide6, `aiohttp` | Kotlin, Material 3, Coroutines, OkHttp, Gson |
| **SSDP TV Discovery & Manual IP** | ✅ (`239.255.255.250:1900` + `:1686`) | ✅ Multicast + Unicast + `:1686` concurrent probe |
| **Android Mobile Hotspot (SoftAP)** | N/A (connects to hotspot LAN) | ✅ SoftAP interface priority (`ap*`/`swlan*`), bypasses cellular `rmnet` |
| **Concurrent Range Streaming Proxy** | ✅ `aiohttp` (configurable connections & chunk MB) | ✅ OkHttp sliding-window prefetch (configurable) |
| **Multi-Playlist Manager + Search** | ✅ Resizable sidebar, drag & drop, `.m3u` save/append | ✅ Navigation drawer, SAF `.m3u`/video pickers |
| **Live TV Folder Sync (GENA NOTIFY)** | ✅ Instant refresh on TV Media Player | ✅ Instant refresh on TV Media Player |
| **Seamless Play/Pause (No Restart Bug)** | ✅ Live `GetTransportInfo` + mutex | ✅ Live `GetTransportInfo` + `Mutex` |
| **Coalesced Seek (`+30s` × 3 = `+1:30`)** | ✅ `request_seek` debounce + `BUFFERING ◌` badge | ✅ `requestSeek` debounce + spinner & normalized pills |
| **Last Played Episode & Timestamp Memory** | ✅ Auto-resume `Seek` on TV (`config.json`) | ✅ Auto-resume `Seek` on TV (`lg_cast_state.json`) |
| **Subtitles ON/OFF (`X_SetSubtitle`)** | ✅ + syncs via `X_GetSubtitle` | ✅ + syncs via `X_GetSubtitle` |
| **Tracks & Subtitle Size Control (SSAP)** | ✅ `TvRemoteDialog` (SUB/Audio D-pad + SSAP pairing) | ✅ `sheet_tv_remote` (SUB/Audio D-pad + SSAP pairing) |
| **Background WakeLock Survival** | Runs as desktop window | ✅ Termux-style `PARTIAL_WAKE_LOCK` + `WifiLock` + `stopWithTask="false"` + notification-only exit |
| **Standalone Package** | `LG Cast Player.exe` (PyInstaller) | `LG-Cast-Player.apk` (`minSdk 24`, `targetSdk 34`) |

---

## Repository Layout

```text
.
├── .github/
│   ├── pull_request_template.md
│   └── workflows/
│       └── ci.yml                  # CI verification for Windows & Android builds
├── windows/
│   ├── lg_cast/                    # Modular Python package (backend + Qt GUI)
│   │   ├── __init__.py             # Public backend package exports
│   │   ├── models.py               # Episode/DLNA/DMS dataclasses, M3U I/O, DIDL-Lite XML & time helpers
│   │   ├── dlna.py                 # SSDP discovery & DLNA SOAP AVTransport/RenderingControl client
│   │   ├── media_server.py         # ContentDirectory/ConnectionManager SCPD & SSDP advertiser
│   │   ├── proxy.py                # Concurrent aiohttp Range proxy, local DMS server & GENA NOTIFY
│   │   ├── playback.py             # PlaylistController, coalesced seek & TV state monitor
│   │   ├── ssap.py                 # webOS SSAP WebSocket & pointer-input remote client
│   │   ├── cli.py                  # Interactive CLI runner & argument parser
│   │   └── gui/
│   │       ├── __init__.py         # GUI package exports
│   │       ├── theme.py            # Windows 11 dark QSS theme, DWM titlebar & JSON config helpers
│   │       ├── widgets.py          # Crisp QPainter icons, ClickableSlider, ElidedLabel & signals
│   │       ├── dialogs.py          # URL, Proxy Settings, Log Viewer & LG TV SSAP Remote dialogs
│   │       └── main_window.py      # LGCastWindow desktop UI & playback/playlist orchestration
│   ├── cast_playlist.py            # CLI entrypoint (wraps lg_cast.cli)
│   ├── lg_cast_gui.py              # GUI entrypoint (wraps lg_cast.gui)
│   ├── app_icon.ico                # App icon
│   ├── requirements.txt            # Python dependencies
│   └── build_exe.ps1               # PyInstaller build script -> dist/ & LG Cast Player.exe
├── android/
│   ├── app/src/main/java/com/lgcast/player/
│   │   ├── MainActivity.kt         # Material 3 UI, drawer, TV picker, full player & remote sheets
│   │   ├── CastRepository.kt       # App state, playlist/position persistence, transport & SSAP glue
│   │   ├── CastService.kt          # Persistent foreground service (CpuWakeLock + WifiLock + MulticastLock)
│   │   ├── DlnaController.kt       # SSDP discovery, SOAP client, seek-hold & resume controller
│   │   ├── ConcurrentProxyServer.kt# Parallel HTTP Range streaming & DMS/GENA server
│   │   ├── MediaServerManager.kt   # ContentDirectory DIDL-Lite XML & multi-interface SSDP advertiser
│   │   ├── LgWebOsSsapClient.kt    # webOS SSAP WebSocket + Pointer Input socket client
│   │   ├── NetworkUtils.kt         # Hotspot SoftAP / Wi-Fi interface selection & ARP/subnet helpers
│   │   └── Models.kt               # Data classes & M3U / time / URI helpers
│   ├── build.gradle
│   └── gradlew / gradlew.bat
├── CONTRIBUTING.md
├── LICENSE
└── README.md
```

---

## Quick Start

### 1. Windows (`windows/`)

#### Run from Python
```powershell
cd windows
pip install -r requirements.txt
python lg_cast_gui.py
```

#### Run CLI directly (optional)
```powershell
python windows/cast_playlist.py "path/to/playlist.m3u" --start 1
# or stream a direct URL:
python windows/cast_playlist.py "https://example.com/movie.mkv" --conns 6 --chunk-mb 2
```

#### Build Standalone `LG Cast Player.exe`
```powershell
./windows/build_exe.ps1
```
Outputs `LG Cast Player.exe` at the repository root (and in `dist/`).

---

### 2. Android (`android/`)

#### Prerequisites
- JDK 17
- Android SDK (API 34) configured in `android/local.properties` (`sdk.dir=...`) or `ANDROID_HOME`

#### Build Debug APK
```powershell
cd android
.\gradlew.bat assembleDebug --no-daemon
```
The compiled APK is generated at `android/app/build/outputs/apk/debug/app-debug.apk`.

#### Install via ADB
```powershell
adb install -r android\app\build\outputs\apk\debug\app-debug.apk
```

---

## Hotspot & TV Tips

### Casting Over Android Mobile Hotspot
When your LG TV is connected to your phone's Wi-Fi Hotspot (SoftAP) with Mobile Data active:
- Android's default active network points to cellular (`rmnet`), and SoftAP often drops UDP multicast.
- **LG Cast Player** automatically filters out cellular/VPN interfaces (`rmnet`, `ccmni`, `tun`, `ppp`), prioritizes Hotspot/Wi-Fi interfaces (`ap*`, `swlan*`, `softap*`, `wlan*`), sends **unicast SSDP `M-SEARCH`** packets alongside interface-bound multicast, and falls back to fast concurrent HTTP probing on LG's port `1686`.

### Background Keep-Alive (Android)
- On first launch, tap **Allow Unrestricted** on the *Keep Alive in Background* prompt (or use `⋮` → **Keep Alive / Battery Settings**).
- While active, `CastService` holds `PARTIAL_WAKE_LOCK`, `WifiLock`, and `MulticastLock` with `stopWithTask="false"` — closing the app from Recents keeps streaming alive.
- To shut everything down completely, tap **Stop & Exit** in the persistent notification.

### LG webOS API Behavior: Subtitles, Audio Tracks & Subtitle Size
Inspection of LG webOS DMR UPnP descriptors (`AVTransport` and `RenderingControl` on port `1686`) shows:
- Over **DLNA/UPnP**, LG TVs expose `X_GetSubtitle` and `X_SetSubtitle` (`ON` / `OFF`) and `X_LG_Seek`, **but no UPnP action exists** to switch MKV audio tracks, switch subtitle tracks, or resize subtitles.
- To bridge that gap, both apps include an integrated **LG webOS SSAP Remote (`Tracks` / `Tracks / Sub`)** connecting over WebSockets (`wss://<tv_ip>:3001` / `ws://<tv_ip>:3000`):
  1. Enable **LG Connect Apps** on your TV (*Settings → Connection → LG Connect Apps*).
  2. Tap **Tracks** (`Tracks / Sub` on Windows) and accept the one-time pairing prompt on the TV screen (`client-key` is saved per TV IP).
  3. Tap **Open TV SUB / Track Bar (↓)** and use the built-in D-Pad (`▲ ◀ OK ▶ ▼ Back Exit`) to change **Subtitle Track**, **Subtitle Size / Color / Sync**, and **Audio Language** directly inside LG Media Player.

---

## License

MIT License — see [LICENSE](LICENSE).
