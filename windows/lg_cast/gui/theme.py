"""Application dark stylesheet, config persistence, and Windows titlebar theming."""

from __future__ import annotations

import ctypes
import json
import os
from pathlib import Path
import sys

from PySide6.QtWidgets import QWidget

VIDEO_EXTS = {".mkv", ".mp4", ".m4v", ".mov", ".avi", ".ts", ".m2ts", ".webm"}
VIDEO_FILTER = "Video files (*.mkv *.mp4 *.m4v *.mov *.avi *.ts *.m2ts *.webm);;All files (*.*)"
M3U_FILTER = "M3U Playlists (*.m3u *.m3u8);;All files (*.*)"
CONFIG_PATH = Path(os.environ.get("APPDATA") or Path.home()) / "LG Cast Player" / "config.json"


APP_QSS = """
* {
    font-family: "Segoe UI", "Segoe UI Variable", sans-serif;
    color: #f1f5f9;
}
QMainWindow, QDialog {
    background-color: #0f131b;
}
QMenuBar {
    background-color: #0b0e14;
    color: #cbd5e1;
    border-bottom: 1px solid #1e2536;
    padding: 3px 8px;
    font-size: 12px;
}
QMenuBar::item {
    background: transparent;
    padding: 5px 10px;
    border-radius: 5px;
}
QMenuBar::item:selected {
    background-color: #1f2738;
    color: #ffffff;
}
QMenu {
    background-color: #181e2c;
    border: 1px solid #2c3549;
    border-radius: 8px;
    padding: 5px;
}
QMenu::item {
    padding: 6px 24px 6px 14px;
    border-radius: 5px;
}
QMenu::item:selected {
    background-color: #293349;
    color: #ffffff;
}
QMenu::separator {
    height: 1px;
    background: #283044;
    margin: 4px 8px;
}
QSplitter::handle {
    background-color: #1c2231;
    width: 2px;
}
QSplitter::handle:hover {
    background-color: #e11d48;
}
QFrame#Sidebar {
    background-color: #0c1017;
}
QFrame#MainArea {
    background-color: #131822;
}
QFrame#Card {
    background-color: #181e2b;
    border: 1px solid #252e42;
    border-radius: 10px;
}
QFrame#PlayerBar {
    background-color: #0a0d13;
    border-top: 1px solid #1e2536;
}
QLabel#SectionLabel {
    color: #94a3b8;
    font-size: 11px;
    font-weight: 700;
    letter-spacing: 0.6px;
}
QLabel#PageTitle {
    color: #f8fafc;
    font-size: 20px;
    font-weight: 700;
}
QLabel#Subtle {
    color: #94a3b8;
    font-size: 12px;
}
QLabel#Badge {
    background-color: #1f2738;
    color: #94a3b8;
    border-radius: 5px;
    padding: 2px 8px;
    font-size: 10px;
    font-weight: 700;
}
QPushButton {
    background-color: #1e2536;
    color: #e2e8f0;
    border: 1px solid #2b344a;
    border-radius: 7px;
    padding: 6px 12px;
    font-size: 12px;
    font-weight: 500;
}
QPushButton:hover {
    background-color: #283247;
    border-color: #394663;
}
QPushButton:pressed {
    background-color: #19202e;
}
QPushButton#PrimaryBtn {
    background-color: #e11d48;
    color: #ffffff;
    border: none;
    font-weight: 600;
}
QPushButton#PrimaryBtn:hover {
    background-color: #f43f5e;
}
QPushButton#PrimaryBtn:pressed {
    background-color: #be123c;
}
QPushButton#PlayCircle {
    background-color: #e11d48;
    color: #ffffff;
    border: none;
    border-radius: 19px;
    min-width: 38px;
    max-width: 38px;
    min-height: 38px;
    max-height: 38px;
    padding: 0px;
}
QPushButton#PlayCircle:hover {
    background-color: #f43f5e;
}
QPushButton#IconBtn {
    background-color: transparent;
    border: 1px solid transparent;
    border-radius: 6px;
    padding: 5px 8px;
}
QPushButton#IconBtn:hover {
    background-color: #1f2738;
    border-color: #2c364d;
}
QPushButton#GhostBtn {
    background-color: #161c28;
    border: 1px solid #263044;
    border-radius: 6px;
    padding: 4px 10px;
    font-size: 11px;
}
QPushButton#GhostBtn:hover {
    background-color: #222a3b;
}
QPushButton#PillToggle[active="true"] {
    background-color: #163042;
    color: #38bdf8;
    border: 1px solid #235372;
}
QComboBox, QLineEdit, QSpinBox, QDoubleSpinBox {
    background-color: #171d29;
    border: 1px solid #2a3347;
    border-radius: 7px;
    padding: 6px 10px;
    color: #f1f5f9;
    font-size: 12px;
}
QComboBox:hover, QLineEdit:hover, QLineEdit:focus {
    border-color: #3e4d6b;
}
QComboBox::drop-down {
    border: none;
    width: 24px;
}
QComboBox QAbstractItemView {
    background-color: #181e2c;
    border: 1px solid #2c3549;
    selection-background-color: #283247;
    outline: 0;
}
QListWidget {
    background-color: transparent;
    border: none;
    outline: 0;
    font-size: 12px;
}
QListWidget::item {
    padding: 8px 10px;
    border-radius: 7px;
    margin-bottom: 2px;
    color: #cbd5e1;
}
QListWidget::item:hover {
    background-color: #19202e;
}
QListWidget::item:selected {
    background-color: #232c40;
    color: #ffffff;
    font-weight: 600;
}
QTableWidget {
    background-color: #131822;
    alternate-background-color: #161c28;
    border: 1px solid #222a3b;
    border-radius: 10px;
    gridline-color: transparent;
    outline: 0;
    font-size: 12.5px;
    selection-background-color: #252f45;
}
QTableWidget::item {
    padding: 6px 10px;
    border-bottom: 1px solid #1b2231;
}
QTableWidget::item:hover {
    background-color: #1d2434;
}
QHeaderView::section {
    background-color: #171d2a;
    color: #94a3b8;
    border: none;
    border-bottom: 1px solid #242d40;
    padding: 8px 10px;
    font-size: 11px;
    font-weight: 700;
}
QSlider::groove:horizontal {
    height: 5px;
    background: #252e42;
    border-radius: 2px;
}
QSlider::sub-page:horizontal {
    background: #e11d48;
    border-radius: 2px;
}
QSlider#VolSlider::sub-page:horizontal {
    background: #38bdf8;
    border-radius: 2px;
}
QSlider::handle:horizontal {
    background: #f8fafc;
    width: 13px;
    height: 13px;
    margin: -4px 0;
    border-radius: 6px;
}
QSlider::handle:horizontal:hover {
    background: #ffffff;
    width: 15px;
    height: 15px;
    margin: -5px 0;
    border-radius: 7px;
}
QScrollBar:vertical {
    background: transparent;
    width: 8px;
    margin: 2px;
}
QScrollBar::handle:vertical {
    background: #2c354a;
    border-radius: 4px;
    min-height: 24px;
}
QScrollBar::handle:vertical:hover {
    background: #3d4966;
}
QScrollBar::add-line:vertical, QScrollBar::sub-line:vertical {
    height: 0px;
}
QStatusBar {
    background-color: #07090d;
    color: #64748b;
    border-top: 1px solid #171d29;
    font-size: 11px;
    padding: 2px 10px;
}
"""


def resource_path(name: str) -> Path:
    """Resolve bundled asset path in PyInstaller or windows/ source directory."""
    meipass = getattr(sys, "_MEIPASS", None)
    if meipass is not None:
        return Path(meipass) / name
    return Path(__file__).resolve().parents[2] / name


def apply_windows_dark_titlebar(widget: QWidget) -> None:
    """Enable dark titlebar chrome on Windows 10/11 via DWM API."""
    try:
        hwnd = int(widget.winId())
        val = ctypes.c_int(1)
        for attr in (20, 19):
            ctypes.windll.dwmapi.DwmSetWindowAttribute(hwnd, attr, ctypes.byref(val), ctypes.sizeof(val))
    except Exception:
        pass


def load_app_config() -> dict:
    """Load persisted JSON config from APPDATA."""
    try:
        if CONFIG_PATH.is_file():
            return json.loads(CONFIG_PATH.read_text(encoding="utf-8"))
    except Exception:
        pass
    return {}


def save_app_config(data: dict) -> None:
    """Persist JSON config to APPDATA."""
    try:
        CONFIG_PATH.parent.mkdir(parents=True, exist_ok=True)
        CONFIG_PATH.write_text(json.dumps(data, indent=2), encoding="utf-8")
    except Exception:
        pass
