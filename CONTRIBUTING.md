# Contributing to LG Cast Player

Thank you for helping improve **LG Cast Player**!

## Project Structure

- `windows/` — Python + PySide6 desktop GUI (`lg_cast_gui.py`) and DLNA/SSDP/HTTP-Range core (`cast_playlist.py`).
- `android/` — Native Kotlin + Material 3 Android app (`minSdk 24`, `targetSdk 34`).

## Protocol Guidelines

1. **Keep Windows & Android in feature parity** whenever changing playlist behavior, DLNA SOAP actions, seek coalescing, or saved-position logic.
2. **Respect LG webOS DLNA quirks**:
   - TVs fetch metadata and byte ranges lazily via HTTP `HEAD` / `GET Range`; always serve accurate `Content-Length`, `Content-Range`, `Accept-Ranges: bytes`, and `contentFeatures.dlna.org`.
   - When modifying `ContentDirectory` playlists, always emit UPnP **GENA `NOTIFY`** updates (`SystemUpdateID` + `ContainerUpdateIDs`) so LG Media Player updates without reconnecting.
   - Never call `SetAVTransportURI` during `TRANSITIONING`, `LG_TRANSITIONING`, or `PAUSED` states during Play/Pause toggles.
3. **Never commit personal `.m3u` files, tokens, `.exe`, or `.apk` artifacts.**

## Running Checks Locally

- **Windows:**
  ```powershell
  python -m py_compile windows/cast_playlist.py windows/lg_cast_gui.py
  ./windows/build_exe.ps1
  ```
- **Android:**
  ```powershell
  cd android
  .\gradlew.bat assembleDebug --no-daemon
  ```
