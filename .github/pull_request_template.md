## Summary
<!-- Briefly describe what this PR changes and why. -->

## Target Platform(s)
- [ ] Windows (`windows/`)
- [ ] Android (`android/`)
- [ ] Documentation / CI

## Category
- [ ] DLNA / SSDP / MediaServer (`ContentDirectory`, GENA `NOTIFY`)
- [ ] Concurrent HTTP Range Proxy
- [ ] LG webOS SSAP Remote / Subtitles / Tracks
- [ ] Playback Controls / Seek Coalescing / Resume Memory
- [ ] Background Keep-Alive / WakeLock / Hotspot Networking
- [ ] UI / UX

## Verification
- [ ] `python -m py_compile windows/cast_playlist.py windows/lg_cast_gui.py`
- [ ] Packaged standalone Windows `.exe` via `windows/build_exe.ps1` (if UI/CLI touched)
- [ ] Android APK builds via `.\gradlew.bat assembleDebug --no-daemon` in `android/`
- [ ] Verified on a physical LG webOS TV (model: _____________)
  - [ ] SSDP / Hotspot discovery & `LG-Cast` Media Server browse
  - [ ] Concurrent stream + byte-range seek (`+30s` stacking, Pause/Resume)
  - [ ] Resume position persistence across restart
