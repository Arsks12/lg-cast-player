#!/usr/bin/env python3
"""Modern Windows 11 Desktop Media Player & DLNA Caster (PySide6 / Qt 6).

Thin entrypoint wrapping the modular ``lg_cast.gui`` package.
"""

from __future__ import annotations

from lg_cast.gui import LGCastWindow, main
from lg_cast.gui.dialogs import LogDialog, SettingsDialog, TvRemoteDialog, URLDialog
from lg_cast.gui.theme import (
    APP_QSS,
    CONFIG_PATH,
    M3U_FILTER,
    VIDEO_EXTS,
    VIDEO_FILTER,
    apply_windows_dark_titlebar,
    load_app_config,
    resource_path,
    save_app_config,
)
from lg_cast.gui.widgets import AppSignals, ClickableSlider, ElidedLabel, PlaylistTab, make_icon

__all__ = [
    "APP_QSS",
    "AppSignals",
    "CONFIG_PATH",
    "ClickableSlider",
    "ElidedLabel",
    "LGCastWindow",
    "LogDialog",
    "M3U_FILTER",
    "PlaylistTab",
    "SettingsDialog",
    "TvRemoteDialog",
    "URLDialog",
    "VIDEO_EXTS",
    "VIDEO_FILTER",
    "apply_windows_dark_titlebar",
    "load_app_config",
    "main",
    "make_icon",
    "resource_path",
    "save_app_config",
]

if __name__ == "__main__":
    raise SystemExit(main())
