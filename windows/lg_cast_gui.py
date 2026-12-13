#!/usr/bin/env python3
"""Modern Windows 11 Desktop Media Player & DLNA Caster (PySide6 / Qt 6).

Features:
- Fully resizable UI (QSplitter sidebar + responsive table & player bar + saved geometry)
- Native dark menus, crisp QPainter vector icons, smooth custom sliders
- Drag & drop .m3u playlists or local video files directly onto the window
- Multi-playlist manager with live UPnP GENA NOTIFY refresh to LG TVs
- Concurrent aiohttp streaming proxy + full TV transport, seek, volume, and subtitles
"""

from __future__ import annotations

import ctypes
from dataclasses import dataclass
import json
import os
from pathlib import Path
import sys
import threading
import time

from PySide6.QtCore import QObject, QPointF, QRectF, QSize, Qt, Signal
from PySide6.QtGui import QAction, QColor, QDragEnterEvent, QDropEvent, QIcon, QKeySequence, QPainter, QPainterPath, QPen, QPixmap
from PySide6.QtWidgets import (
    QAbstractItemView,
    QApplication,
    QCheckBox,
    QComboBox,
    QDialog,
    QDoubleSpinBox,
    QFileDialog,
    QFormLayout,
    QFrame,
    QGridLayout,
    QHBoxLayout,
    QHeaderView,
    QInputDialog,
    QLabel,
    QLineEdit,
    QListWidget,
    QListWidgetItem,
    QMainWindow,
    QMenu,
    QMessageBox,
    QPushButton,
    QSizePolicy,
    QSlider,
    QSpinBox,
    QSplitter,
    QStatusBar,
    QStyle,
    QStyleOptionSlider,
    QTableWidget,
    QTableWidgetItem,
    QTextEdit,
    QVBoxLayout,
    QWidget,
)

import cast_playlist as cp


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
    base = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))
    return base / name


def apply_windows_dark_titlebar(widget: QWidget) -> None:
    try:
        hwnd = int(widget.winId())
        val = ctypes.c_int(1)
        for attr in (20, 19):
            ctypes.windll.dwmapi.DwmSetWindowAttribute(hwnd, attr, ctypes.byref(val), ctypes.sizeof(val))
    except Exception:
        pass


def load_app_config() -> dict:
    try:
        if CONFIG_PATH.is_file():
            return json.loads(CONFIG_PATH.read_text(encoding="utf-8"))
    except Exception:
        pass
    return {}


def save_app_config(data: dict) -> None:
    try:
        CONFIG_PATH.parent.mkdir(parents=True, exist_ok=True)
        CONFIG_PATH.write_text(json.dumps(data, indent=2), encoding="utf-8")
    except Exception:
        pass


def make_icon(kind: str, color: str = "#e2e8f0", size: int = 18) -> QIcon:
    """Draws crisp DPI-independent vector icons using QPainter."""
    pm = QPixmap(size, size)
    pm.fill(Qt.transparent)
    p = QPainter(pm)
    p.setRenderHint(QPainter.Antialiasing)
    c = QColor(color)
    pen = QPen(c, max(1.5, size * 0.1), Qt.SolidLine, Qt.RoundCap, Qt.RoundJoin)
    p.setPen(pen)
    s = float(size)

    if kind == "play":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        path = QPainterPath()
        path.moveTo(s * 0.30, s * 0.20)
        path.lineTo(s * 0.78, s * 0.50)
        path.lineTo(s * 0.30, s * 0.80)
        path.closeSubpath()
        p.drawPath(path)
    elif kind == "pause":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        p.drawRoundedRect(QRectF(s * 0.24, s * 0.22, s * 0.19, s * 0.56), 1.5, 1.5)
        p.drawRoundedRect(QRectF(s * 0.57, s * 0.22, s * 0.19, s * 0.56), 1.5, 1.5)
    elif kind == "stop":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        p.drawRoundedRect(QRectF(s * 0.26, s * 0.26, s * 0.48, s * 0.48), 2.0, 2.0)
    elif kind == "next":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        path = QPainterPath()
        path.moveTo(s * 0.20, s * 0.22)
        path.lineTo(s * 0.62, s * 0.50)
        path.lineTo(s * 0.20, s * 0.78)
        path.closeSubpath()
        p.drawPath(path)
        p.drawRoundedRect(QRectF(s * 0.68, s * 0.23, s * 0.12, s * 0.54), 1.5, 1.5)
    elif kind == "prev":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        p.drawRoundedRect(QRectF(s * 0.20, s * 0.23, s * 0.12, s * 0.54), 1.5, 1.5)
        path = QPainterPath()
        path.moveTo(s * 0.80, s * 0.22)
        path.lineTo(s * 0.38, s * 0.50)
        path.lineTo(s * 0.80, s * 0.78)
        path.closeSubpath()
        p.drawPath(path)
    elif kind == "globe":
        p.drawEllipse(QRectF(s * 0.16, s * 0.16, s * 0.68, s * 0.68))
        p.drawEllipse(QRectF(s * 0.34, s * 0.16, s * 0.32, s * 0.68))
        p.drawLine(QPointF(s * 0.17, s * 0.50), QPointF(s * 0.83, s * 0.50))
    elif kind == "folder":
        path = QPainterPath()
        path.moveTo(s * 0.15, s * 0.28)
        path.lineTo(s * 0.40, s * 0.28)
        path.lineTo(s * 0.48, s * 0.38)
        path.lineTo(s * 0.85, s * 0.38)
        path.lineTo(s * 0.85, s * 0.76)
        path.lineTo(s * 0.15, s * 0.76)
        path.closeSubpath()
        p.drawPath(path)
    elif kind == "plus":
        p.drawLine(QPointF(s * 0.50, s * 0.22), QPointF(s * 0.50, s * 0.78))
        p.drawLine(QPointF(s * 0.22, s * 0.50), QPointF(s * 0.78, s * 0.50))
    elif kind == "up":
        path = QPainterPath()
        path.moveTo(s * 0.24, s * 0.62)
        path.lineTo(s * 0.50, s * 0.34)
        path.lineTo(s * 0.76, s * 0.62)
        p.drawPath(path)
    elif kind == "down":
        path = QPainterPath()
        path.moveTo(s * 0.24, s * 0.38)
        path.lineTo(s * 0.50, s * 0.66)
        path.lineTo(s * 0.76, s * 0.38)
        p.drawPath(path)
    elif kind == "volume":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        path = QPainterPath()
        path.moveTo(s * 0.16, s * 0.38)
        path.lineTo(s * 0.34, s * 0.38)
        path.lineTo(s * 0.54, s * 0.22)
        path.lineTo(s * 0.54, s * 0.78)
        path.lineTo(s * 0.34, s * 0.62)
        path.lineTo(s * 0.16, s * 0.62)
        path.closeSubpath()
        p.drawPath(path)
        p.setPen(pen)
        p.setBrush(Qt.NoBrush)
        p.drawArc(QRectF(s * 0.52, s * 0.32, s * 0.24, s * 0.36), -50 * 16, 100 * 16)
        p.drawArc(QRectF(s * 0.56, s * 0.20, s * 0.32, s * 0.60), -55 * 16, 110 * 16)
    elif kind == "mute":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        path = QPainterPath()
        path.moveTo(s * 0.16, s * 0.38)
        path.lineTo(s * 0.34, s * 0.38)
        path.lineTo(s * 0.54, s * 0.22)
        path.lineTo(s * 0.54, s * 0.78)
        path.lineTo(s * 0.34, s * 0.62)
        path.lineTo(s * 0.16, s * 0.62)
        path.closeSubpath()
        p.drawPath(path)
        p.setPen(pen)
        p.drawLine(QPointF(s * 0.65, s * 0.36), QPointF(s * 0.85, s * 0.64))
        p.drawLine(QPointF(s * 0.85, s * 0.36), QPointF(s * 0.65, s * 0.64))
    elif kind == "refresh":
        p.drawArc(QRectF(s * 0.18, s * 0.18, s * 0.64, s * 0.64), 35 * 16, 290 * 16)
        p.drawLine(QPointF(s * 0.72, s * 0.20), QPointF(s * 0.82, s * 0.34))
        p.drawLine(QPointF(s * 0.82, s * 0.34), QPointF(s * 0.64, s * 0.36))

    p.end()
    return QIcon(pm)


class ClickableSlider(QSlider):
    """QSlider that supports direct click-to-jump as well as smooth dragging."""

    def mousePressEvent(self, event) -> None:
        if event.button() == Qt.LeftButton:
            opt = QStyleOptionSlider()
            self.initStyleOption(opt)
            groove = self.style().subControlRect(QStyle.CC_Slider, opt, QStyle.SC_SliderGroove, self)
            handle = self.style().subControlRect(QStyle.CC_Slider, opt, QStyle.SC_SliderHandle, self)
            if not handle.contains(event.position().toPoint()):
                span = max(1, groove.width() - handle.width())
                pos = event.position().x() - groove.x() - handle.width() / 2.0
                val = QStyle.sliderValueFromPosition(self.minimum(), self.maximum(), int(pos), span)
                self.setValue(val)
        super().mousePressEvent(event)


class ElidedLabel(QLabel):
    """QLabel that smoothly elides long titles when the window shrinks."""

    def __init__(self, text: str = "", parent: QWidget | None = None) -> None:
        super().__init__(text, parent)
        self._full_text = text
        self.setMinimumWidth(40)

    def setText(self, text: str) -> None:  # type: ignore[override]
        self._full_text = text
        self._apply_elide()

    def resizeEvent(self, event) -> None:
        super().resizeEvent(event)
        self._apply_elide()

    def _apply_elide(self) -> None:
        elided = self.fontMetrics().elidedText(self._full_text, Qt.ElideRight, max(20, self.width() - 4))
        super().setText(elided)


@dataclass
class PlaylistTab:
    pl_id: int
    title: str
    file_path: str | None
    episodes: list[cp.Episode]


class AppSignals(QObject):
    tvs_discovered = Signal(list)
    tv_state = Signal(dict)
    volume_updated = Signal(int, bool)
    subtitle_synced = Signal(bool)
    ssap_status = Signal(str, str)
    progress_updated = Signal(object, int, int, bool)
    toast_msg = Signal(str)
    log_msg = Signal(str)
    url_probed = Signal(object, bool)
    tree_refresh = Signal()


class URLDialog(QDialog):
    def __init__(
        self,
        parent: QWidget,
        title: str = "Open Network Stream",
        initial_url: str = "",
        initial_name: str = "",
        allow_play_now: bool = True,
    ) -> None:
        super().__init__(parent)
        self.setWindowTitle(title)
        self.setMinimumWidth(520)
        apply_windows_dark_titlebar(self)
        self.play_now = False

        layout = QVBoxLayout(self)
        layout.setContentsMargins(20, 18, 20, 18)
        layout.setSpacing(10)

        lbl1 = QLabel("Stream URL (http:// or https://)")
        lbl1.setStyleSheet("font-weight: 600; font-size: 12px;")
        self.url_edit = QLineEdit(initial_url)
        self.url_edit.setPlaceholderText("https://...")
        self.url_edit.setClearButtonEnabled(True)

        lbl2 = QLabel("Display Title (optional)")
        lbl2.setObjectName("Subtle")
        self.name_edit = QLineEdit(initial_name)
        self.name_edit.setPlaceholderText("Auto-detected from URL if empty")
        self.name_edit.setClearButtonEnabled(True)

        btn_row = QHBoxLayout()
        btn_row.addStretch()
        cancel_btn = QPushButton("Cancel")
        cancel_btn.clicked.connect(self.reject)
        btn_row.addWidget(cancel_btn)

        add_btn = QPushButton("Save" if not allow_play_now else "Add to Playlist")
        add_btn.clicked.connect(lambda: self._accept(False))
        btn_row.addWidget(add_btn)

        if allow_play_now:
            play_btn = QPushButton("Play Now")
            play_btn.setObjectName("PrimaryBtn")
            play_btn.setDefault(True)
            play_btn.clicked.connect(lambda: self._accept(True))
            btn_row.addWidget(play_btn)

        layout.addWidget(lbl1)
        layout.addWidget(self.url_edit)
        layout.addWidget(lbl2)
        layout.addWidget(self.name_edit)
        layout.addSpacing(6)
        layout.addLayout(btn_row)

    def _accept(self, play_now: bool) -> None:
        if not self.url_edit.text().strip():
            QMessageBox.warning(self, "Missing URL", "Please enter a stream URL or file path.")
            return
        self.play_now = play_now
        self.accept()


class SettingsDialog(QDialog):
    def __init__(self, parent: "LGCastWindow") -> None:
        super().__init__(parent)
        self.win = parent
        self.setWindowTitle("Streaming & Playback Settings")
        self.setMinimumWidth(380)
        apply_windows_dark_titlebar(self)

        layout = QVBoxLayout(self)
        layout.setContentsMargins(20, 18, 20, 18)
        layout.setSpacing(14)

        form = QFormLayout()
        form.setSpacing(10)

        self.conn_spin = QSpinBox()
        self.conn_spin.setRange(1, 16)
        self.conn_spin.setValue(parent.connections)

        self.chunk_spin = QDoubleSpinBox()
        self.chunk_spin.setRange(0.5, 8.0)
        self.chunk_spin.setSingleStep(0.5)
        self.chunk_spin.setValue(parent.chunk_mb)

        self.auto_chk = QCheckBox("Auto-play next episode & enable TV Next button")
        self.auto_chk.setChecked(parent.autoplay)

        form.addRow("Concurrent connections (aiohttp):", self.conn_spin)
        form.addRow("Chunk size (MB):", self.chunk_spin)
        layout.addLayout(form)
        layout.addWidget(self.auto_chk)

        btns = QHBoxLayout()
        btns.addStretch()
        cancel_btn = QPushButton("Cancel")
        cancel_btn.clicked.connect(self.reject)
        apply_btn = QPushButton("Apply")
        apply_btn.setObjectName("PrimaryBtn")
        apply_btn.clicked.connect(self._save)
        btns.addWidget(cancel_btn)
        btns.addWidget(apply_btn)
        layout.addLayout(btns)

    def _save(self) -> None:
        self.win.apply_settings(
            self.conn_spin.value(),
            self.chunk_spin.value(),
            self.auto_chk.isChecked(),
        )
        self.accept()


class LogDialog(QDialog):
    def __init__(self, parent: QWidget, lines: list[str]) -> None:
        super().__init__(parent)
        self.setWindowTitle("Activity Log")
        self.resize(700, 380)
        apply_windows_dark_titlebar(self)

        layout = QVBoxLayout(self)
        layout.setContentsMargins(12, 12, 12, 12)
        edit = QTextEdit()
        edit.setReadOnly(True)
        edit.setStyleSheet("background-color: #0b0e14; border: 1px solid #222a3b; border-radius: 8px; font-family: Consolas; font-size: 11px;")
        edit.setPlainText("\n".join(lines))
        edit.verticalScrollBar().setValue(edit.verticalScrollBar().maximum())
        layout.addWidget(edit)


class TvRemoteDialog(QDialog):
    def __init__(self, parent: "LGCastWindow") -> None:
        super().__init__(parent)
        self.win = parent
        self.setWindowTitle("TV Tracks, Subtitles & Remote")
        self.setMinimumWidth(420)
        apply_windows_dark_titlebar(self)

        layout = QVBoxLayout(self)
        layout.setContentsMargins(18, 16, 18, 18)
        layout.setSpacing(10)

        # Header + Pairing
        hdr = QHBoxLayout()
        hdr_left = QVBoxLayout()
        hdr_left.setSpacing(2)
        title = QLabel("TV Tracks, Subtitles & Remote")
        title.setStyleSheet("font-size: 15px; font-weight: 700; color: #f8fafc;")
        self.status_lbl = QLabel("Pair once to control TV SUB / Audio menus")
        self.status_lbl.setStyleSheet("font-size: 11px; color: #94a3b8;")
        hdr_left.addWidget(title)
        hdr_left.addWidget(self.status_lbl)
        hdr.addLayout(hdr_left, stretch=1)

        self.pair_btn = QPushButton("Pair TV")
        self.pair_btn.clicked.connect(self._on_pair)
        hdr.addWidget(self.pair_btn)
        layout.addLayout(hdr)

        # Primary Bar
        top_row = QHBoxLayout()
        top_row.setSpacing(8)
        self.cc_btn = QPushButton("DLNA CC: ON" if parent.subs_on else "DLNA CC: OFF")
        self.cc_btn.setObjectName("PillToggle")
        self.cc_btn.setProperty("active", "true" if parent.subs_on else "false")
        self.cc_btn.clicked.connect(self._on_cc_toggle)

        open_bar = QPushButton("Open TV SUB / Track Bar (Down)")
        open_bar.setObjectName("PrimaryBtn")
        open_bar.clicked.connect(lambda: parent._send_tv_button("DOWN"))
        top_row.addWidget(self.cc_btn, stretch=1)
        top_row.addWidget(open_bar, stretch=2)
        layout.addLayout(top_row)

        # Quick Keys
        q_row = QHBoxLayout()
        q_row.setSpacing(6)
        for label, key in (("CC Key", "CC"), ("Audio / SAP", "SAP"), ("Info", "INFO"), ("Menu", "MENU")):
            btn = QPushButton(label)
            btn.clicked.connect(lambda _c=False, k=key: parent._send_tv_button(k))
            q_row.addWidget(btn)
        layout.addLayout(q_row)

        # System Caption Size
        sz_row = QHBoxLayout()
        sz_row.setSpacing(6)
        sz_lbl = QLabel("Caption Size:")
        sz_lbl.setStyleSheet("font-size: 11px; color: #94a3b8;")
        sz_row.addWidget(sz_lbl)
        for label, val in (("Small", "small"), ("Normal", "standard"), ("Large", "large")):
            btn = QPushButton(label)
            btn.clicked.connect(lambda _c=False, v=val: self._on_caption_size(v))
            sz_row.addWidget(btn, stretch=1)
        layout.addLayout(sz_row)

        self.feedback_lbl = QLabel("Tip: Click 'Open TV SUB / Track Bar', then navigate to SUB (Track, Size, Color) or Audio using arrows + OK.")
        self.feedback_lbl.setWordWrap(True)
        self.feedback_lbl.setStyleSheet("font-size: 11px; color: #94a3b8;")
        layout.addWidget(self.feedback_lbl)

        # D-Pad Grid
        grid = QGridLayout()
        grid.setSpacing(6)
        dpad_specs = [
            (0, 1, "▲", "UP", False),
            (1, 0, "◀", "LEFT", False),
            (1, 1, "OK", "ENTER", True),
            (1, 2, "▶", "RIGHT", False),
            (2, 0, "Back", "BACK", False),
            (2, 1, "▼", "DOWN", False),
            (2, 2, "Exit", "EXIT", False),
        ]
        for r, c, txt, key, is_ok in dpad_specs:
            b = QPushButton(txt)
            b.setMinimumHeight(34)
            if is_ok:
                b.setStyleSheet("background-color: #222a3c; color: #38bdf8; font-weight: 700; border: 1px solid #334155; border-radius: 6px;")
            b.clicked.connect(lambda _c=False, k=key: parent._send_tv_button(k))
            grid.addWidget(b, r, c)
        layout.addLayout(grid)

        parent.signals.ssap_status.connect(self._update_status)
        parent.signals.subtitle_synced.connect(self._update_cc)
        parent.signals.toast_msg.connect(self._on_toast)

        self._update_status(parent.ssap.state, parent._ssap_status_msg)
        if parent.ssap.state == "DISCONNECTED" and parent.selected_device:
            parent._pair_ssap()

    def _on_pair(self) -> None:
        self.win._pair_ssap(force_repair=(self.win.ssap.state == "PAIRED"))

    def _on_cc_toggle(self) -> None:
        self.win._cmd_toggle_sub()
        self._update_cc(self.win.subs_on)

    def _on_caption_size(self, size: str) -> None:
        def _cb(ok: bool, msg: str) -> None:
            self.win.log(msg)
            self.win.signals.toast_msg.emit(msg)

        self.win.ssap.set_system_caption_size(size, _cb)

    def _update_cc(self, enabled: bool) -> None:
        self.cc_btn.setText("DLNA CC: ON" if enabled else "DLNA CC: OFF")
        self.cc_btn.setProperty("active", "true" if enabled else "false")
        self.cc_btn.style().unpolish(self.cc_btn)
        self.cc_btn.style().polish(self.cc_btn)

    def _update_status(self, st: str, msg: str) -> None:
        self.status_lbl.setText(msg)
        if st == "PAIRED":
            self.pair_btn.setText("Re-pair")
        elif st == "AWAITING_TV_PROMPT":
            self.pair_btn.setText("Allow on TV")
        elif st == "CONNECTING":
            self.pair_btn.setText("Connecting...")
        else:
            self.pair_btn.setText("Pair TV")

    def _on_toast(self, msg: str) -> None:
        self.feedback_lbl.setText(msg)

    def closeEvent(self, event) -> None:
        try:
            self.win.signals.ssap_status.disconnect(self._update_status)
            self.win.signals.subtitle_synced.disconnect(self._update_cc)
            self.win.signals.toast_msg.disconnect(self._on_toast)
        except Exception:
            pass
        super().closeEvent(event)


class LGCastWindow(QMainWindow):
    def __init__(self, initial_target: str | None = None) -> None:
        super().__init__()
        self.setWindowTitle("LG Cast Player")
        self.setMinimumSize(860, 540)
        self.setAcceptDrops(True)
        apply_windows_dark_titlebar(self)

        ico = resource_path("app_icon.ico")
        if ico.is_file():
            self.setWindowIcon(QIcon(str(ico)))

        self.config = load_app_config()
        self.connections = int(self.config.get("connections", 6))
        self.chunk_mb = float(self.config.get("chunk_mb", 2.0))
        self.autoplay = bool(self.config.get("autoplay", True))
        self.recent_playlists: list[str] = [
            p for p in self.config.get("recent_playlists", []) if isinstance(p, str) and Path(p).is_file()
        ][:8]

        self.playlists: list[PlaylistTab] = [PlaylistTab(pl_id=1, title="Playlist 1", file_path=None, episodes=[])]
        self._next_pl_id = 2
        self.view_pl_id = 1
        self.playing_pl_id: int | None = None
        self.devices: list[cp.DLNADevice] = []
        self.selected_device: cp.DLNADevice | None = None

        self.meta_cache = cp.UpstreamMetaCache()
        self.dms: cp.MediaServerConfig | None = None
        self.proxy_app: cp.ConcurrentProxyApp | None = None
        self.srv_thread: cp.AsyncServerThread | None = None
        self.advertiser: cp.SSDPAdvertiser | None = None
        self.ctrl: cp.PlaylistController | None = None
        self.dlna: cp.DLNAClient | None = None

        self.current_state = "STOPPED"
        self.current_dur_sec = 0
        self.current_rel_sec = 0
        self._last_highlighted_idx = -1
        self._last_playing_flag = False
        self._last_pl_box_state: tuple[int | None, bool] | None = None
        self.is_seeking = False
        self.is_muted = False
        self.subs_on = True
        self._desired_playing = False
        self._play_pause_lock = threading.Lock()
        self._log_lines: list[str] = []
        self.ssap_keys: dict[str, str] = dict(self.config.get("ssap_keys") or {})
        self.positions: dict[str, dict] = dict(self.config.get("positions") or {})
        self._last_progress_save = 0.0
        self._restored_ep_idx = int(self.config.get("last_ep_idx") or 0)
        self._ssap_status_msg = "Pair once to control TV SUB / Audio menus"

        self.signals = AppSignals()
        self.signals.tvs_discovered.connect(self._apply_discovered_tvs)
        self.signals.tv_state.connect(self._apply_tv_state)
        self.signals.volume_updated.connect(self._apply_volume)
        self.signals.subtitle_synced.connect(self._apply_subtitle_sync)
        self.signals.ssap_status.connect(self._on_ssap_status)
        self.signals.progress_updated.connect(self._on_progress_updated)
        self.signals.log_msg.connect(self._append_log)
        self.signals.url_probed.connect(self._on_url_probed)
        self.signals.tree_refresh.connect(self._refresh_tree)

        self.ssap = cp.WebOsSsapClient(
            get_key=lambda ip: self.ssap_keys.get(ip),
            set_key=self._save_ssap_key,
            on_status=lambda st, msg: self.signals.ssap_status.emit(st, msg),
            on_log=lambda m: self.log(m),
        )

        self._build_menubar()
        self._build_ui()
        self._restore_window_geometry()
        self._start_server_backend()
        self._load_initial_content(initial_target)
        self.scan_tvs()

    # ------------------------------------------------------------------ Properties
    def _tab_by_id(self, pl_id: int | None) -> PlaylistTab | None:
        if pl_id is None:
            return None
        for t in self.playlists:
            if t.pl_id == pl_id:
                return t
        return None

    def _view_tab(self) -> PlaylistTab:
        t = self._tab_by_id(self.view_pl_id)
        if t is None:
            t = self.playlists[0]
            self.view_pl_id = t.pl_id
        return t

    @property
    def episodes(self) -> list[cp.Episode]:
        return self._view_tab().episodes

    @episodes.setter
    def episodes(self, value: list[cp.Episode]) -> None:
        self._view_tab().episodes = value

    @property
    def playlist_title(self) -> str:
        return self._view_tab().title

    @playlist_title.setter
    def playlist_title(self, value: str) -> None:
        self._view_tab().title = value

    # ------------------------------------------------------------------ Menu & UI
    def _build_menubar(self) -> None:
        mb = self.menuBar()

        file_m = mb.addMenu("&File")
        file_m.addAction("Open Network URL...", QKeySequence("Ctrl+U"), self._open_url_dialog)
        file_m.addAction("Open Local Video(s)...", QKeySequence("Ctrl+O"), self._open_local_files_play)
        file_m.addSeparator()
        file_m.addAction("Open Playlist (.m3u)...", QKeySequence("Ctrl+L"), self._open_m3u)
        self.recent_menu = file_m.addMenu("Recent Playlists")
        file_m.addAction("Save Active Playlist (.m3u)...", QKeySequence("Ctrl+S"), self._save_m3u)
        file_m.addAction("New Empty Playlist", QKeySequence("Ctrl+N"), self._new_playlist)
        file_m.addSeparator()
        file_m.addAction("Exit", self.close)

        pl_m = mb.addMenu("&Playlist")
        pl_m.addAction("Add Network URL...", self._add_url_only)
        pl_m.addAction("Add Local File(s)...", self._add_files_only)
        pl_m.addAction("Append .m3u into Active...", self._append_m3u_to_active)
        pl_m.addSeparator()
        pl_m.addAction("Move Item Up", lambda: self._move_selected(-1))
        pl_m.addAction("Move Item Down", lambda: self._move_selected(1))
        pl_m.addAction("Edit Selected Item...", self._edit_selected)
        pl_m.addAction("Remove Selected", QKeySequence("Delete"), self._remove_selected)
        pl_m.addSeparator()
        pl_m.addAction("Rename Active Playlist...", self._rename_playlist_tab)
        pl_m.addAction("Close Active Playlist", self._close_playlist_tab)
        pl_m.addAction("Clear Items", self._clear_playlist)

        pb_m = mb.addMenu("Play&back")
        pb_m.addAction("Play / Pause", QKeySequence("Space"), self._cmd_play_pause)
        pb_m.addAction("Stop", self._cmd_stop)
        pb_m.addAction("Previous Episode", self._cmd_prev)
        pb_m.addAction("Next Episode", self._cmd_next)
        pb_m.addSeparator()
        pb_m.addAction("Jump to Time...", QKeySequence("Ctrl+G"), self._prompt_jump)
        pb_m.addAction("Skip -30s", lambda: self._cmd_skip(-30))
        pb_m.addAction("Skip +30s", lambda: self._cmd_skip(30))
        pb_m.addAction("Skip Intro (+90s)", lambda: self._cmd_skip(90))
        pb_m.addSeparator()
        pb_m.addAction("Subtitles ON", lambda: self._cmd_sub(True))
        pb_m.addAction("Subtitles OFF", lambda: self._cmd_sub(False))
        pb_m.addAction("Tracks, Sub Size & TV Remote...", self._open_tv_remote_dialog)
        self.autoplay_act = QAction("Auto-play Next Episode", self, checkable=True)
        self.autoplay_act.setChecked(self.autoplay)
        self.autoplay_act.triggered.connect(self._toggle_autoplay_action)
        pb_m.addAction(self.autoplay_act)

        st_m = mb.addMenu("TV && &Settings")
        st_m.addAction("Scan for LG TVs", self.scan_tvs)
        st_m.addAction("Connect by TV IP...", self._prompt_manual_ip)
        st_m.addSeparator()
        st_m.addAction("Streaming Speed & Proxy Settings...", lambda: SettingsDialog(self).exec())
        st_m.addAction("View Activity Log...", lambda: LogDialog(self, self._log_lines).exec())

        self._rebuild_recent_menu()

    def _build_ui(self) -> None:
        root_widget = QWidget()
        self.setCentralWidget(root_widget)
        root_layout = QVBoxLayout(root_widget)
        root_layout.setContentsMargins(0, 0, 0, 0)
        root_layout.setSpacing(0)

        # Resizable horizontal splitter (Sidebar | Main Area)
        self.splitter = QSplitter(Qt.Horizontal)
        self.splitter.setChildrenCollapsible(False)
        root_layout.addWidget(self.splitter, stretch=1)

        # ---------------- Left Sidebar ----------------
        sidebar = QFrame()
        sidebar.setObjectName("Sidebar")
        sidebar.setMinimumWidth(210)
        sb_layout = QVBoxLayout(sidebar)
        sb_layout.setContentsMargins(14, 14, 14, 14)
        sb_layout.setSpacing(12)

        # TV Card
        tv_card = QFrame()
        tv_card.setObjectName("Card")
        tv_lay = QVBoxLayout(tv_card)
        tv_lay.setContentsMargins(12, 10, 12, 12)
        tv_lay.setSpacing(8)

        tv_hdr = QHBoxLayout()
        tv_lbl = QLabel("CAST TO TV")
        tv_lbl.setObjectName("SectionLabel")
        tv_hdr.addWidget(tv_lbl)
        tv_hdr.addStretch()

        scan_btn = QPushButton("Scan")
        scan_btn.setObjectName("GhostBtn")
        scan_btn.setIcon(make_icon("refresh", "#38bdf8", 13))
        scan_btn.clicked.connect(self.scan_tvs)
        ip_btn = QPushButton("IP")
        ip_btn.setObjectName("GhostBtn")
        ip_btn.clicked.connect(self._prompt_manual_ip)
        tv_hdr.addWidget(scan_btn)
        tv_hdr.addWidget(ip_btn)
        tv_lay.addLayout(tv_hdr)

        self.tv_combo = QComboBox()
        self.tv_combo.addItem("Scanning for LG TV...")
        self.tv_combo.currentIndexChanged.connect(self._on_tv_selected)
        tv_lay.addWidget(self.tv_combo)
        sb_layout.addWidget(tv_card)

        # Quick Play Buttons
        play_url_btn = QPushButton(" Play Network URL")
        play_url_btn.setObjectName("PrimaryBtn")
        play_url_btn.setIcon(make_icon("globe", "#ffffff", 16))
        play_url_btn.setMinimumHeight(36)
        play_url_btn.clicked.connect(self._open_url_dialog)
        sb_layout.addWidget(play_url_btn)

        play_file_btn = QPushButton(" Play Local File(s)")
        play_file_btn.setIcon(make_icon("folder", "#e2e8f0", 16))
        play_file_btn.setMinimumHeight(34)
        play_file_btn.clicked.connect(self._open_local_files_play)
        sb_layout.addWidget(play_file_btn)

        div = QFrame()
        div.setFixedHeight(1)
        div.setStyleSheet("background-color: #202738;")
        sb_layout.addWidget(div)

        # Playlists List
        pls_hdr = QHBoxLayout()
        self.pls_hdr_lbl = QLabel("PLAYLISTS (1)")
        self.pls_hdr_lbl.setObjectName("SectionLabel")
        pls_hdr.addWidget(self.pls_hdr_lbl)
        pls_hdr.addStretch()
        new_pl_btn = QPushButton("New")
        new_pl_btn.setObjectName("GhostBtn")
        new_pl_btn.setIcon(make_icon("plus", "#e2e8f0", 12))
        new_pl_btn.clicked.connect(self._new_playlist)
        open_pl_btn = QPushButton("Open")
        open_pl_btn.setObjectName("GhostBtn")
        open_pl_btn.clicked.connect(self._open_m3u)
        pls_hdr.addWidget(new_pl_btn)
        pls_hdr.addWidget(open_pl_btn)
        sb_layout.addLayout(pls_hdr)

        self.pl_list = QListWidget()
        self.pl_list.setContextMenuPolicy(Qt.CustomContextMenu)
        self.pl_list.currentRowChanged.connect(self._on_playlist_row_changed)
        self.pl_list.customContextMenuRequested.connect(self._on_playlist_context_menu)
        sb_layout.addWidget(self.pl_list, stretch=1)

        self.splitter.addWidget(sidebar)

        # ---------------- Main Workspace ----------------
        main_frame = QFrame()
        main_frame.setObjectName("MainArea")
        main_lay = QVBoxLayout(main_frame)
        main_lay.setContentsMargins(22, 18, 22, 14)
        main_lay.setSpacing(12)

        # Header
        self.pl_title_lbl = ElidedLabel("Playlist 1")
        self.pl_title_lbl.setObjectName("PageTitle")
        self.pl_sub_lbl = QLabel("0 items • Drop video files or .m3u playlists here")
        self.pl_sub_lbl.setObjectName("Subtle")
        main_lay.addWidget(self.pl_title_lbl)
        main_lay.addWidget(self.pl_sub_lbl)

        # Toolbar
        tb = QHBoxLayout()
        tb.setSpacing(8)
        self.add_btn = QPushButton(" Add Items ▾")
        self.add_btn.setIcon(make_icon("plus", "#e2e8f0", 14))
        add_menu = QMenu(self)
        add_menu.addAction("Add Network Stream URL...", self._add_url_only)
        add_menu.addAction("Add Local Video File(s)...", self._add_files_only)
        add_menu.addSeparator()
        add_menu.addAction("Append .m3u Playlist...", self._append_m3u_to_active)
        self.add_btn.setMenu(add_menu)

        save_btn = QPushButton("Save .m3u")
        save_btn.clicked.connect(self._save_m3u)
        up_btn = QPushButton()
        up_btn.setIcon(make_icon("up", "#e2e8f0", 14))
        up_btn.setToolTip("Move Up")
        up_btn.clicked.connect(lambda: self._move_selected(-1))
        dn_btn = QPushButton()
        dn_btn.setIcon(make_icon("down", "#e2e8f0", 14))
        dn_btn.setToolTip("Move Down")
        dn_btn.clicked.connect(lambda: self._move_selected(1))
        rm_btn = QPushButton("Remove")
        rm_btn.setStyleSheet("color: #fca5a5;")
        rm_btn.clicked.connect(self._remove_selected)

        tb.addWidget(self.add_btn)
        tb.addWidget(save_btn)
        tb.addWidget(up_btn)
        tb.addWidget(dn_btn)
        tb.addWidget(rm_btn)
        tb.addStretch()

        self.search_edit = QLineEdit()
        self.search_edit.setPlaceholderText("Filter playlist...")
        self.search_edit.setClearButtonEnabled(True)
        self.search_edit.setMinimumWidth(190)
        self.search_edit.setMaximumWidth(280)
        self.search_edit.textChanged.connect(self._refresh_tree)
        tb.addWidget(self.search_edit)
        main_lay.addLayout(tb)

        # Table
        self.table = QTableWidget(0, 3)
        self.table.setHorizontalHeaderLabels(["#", "Title", "Format"])
        self.table.setAlternatingRowColors(True)
        self.table.setSelectionBehavior(QAbstractItemView.SelectRows)
        self.table.setEditTriggers(QAbstractItemView.NoEditTriggers)
        self.table.setShowGrid(False)
        self.table.verticalHeader().setVisible(False)
        self.table.verticalHeader().setDefaultSectionSize(34)
        self.table.setContextMenuPolicy(Qt.CustomContextMenu)
        self.table.itemDoubleClicked.connect(lambda _it: self._play_selected())
        self.table.customContextMenuRequested.connect(self._on_table_context_menu)

        hdr = self.table.horizontalHeader()
        hdr.setSectionResizeMode(0, QHeaderView.Interactive)
        hdr.setSectionResizeMode(1, QHeaderView.Stretch)
        hdr.setSectionResizeMode(2, QHeaderView.Interactive)
        self.table.setColumnWidth(0, 56)
        self.table.setColumnWidth(2, 130)
        main_lay.addWidget(self.table, stretch=1)

        self.splitter.addWidget(main_frame)
        self.splitter.setStretchFactor(0, 0)
        self.splitter.setStretchFactor(1, 1)
        self.splitter.setSizes([270, 850])

        # ---------------- Bottom Full-Width Player Bar ----------------
        player_bar = QFrame()
        player_bar.setObjectName("PlayerBar")
        player_bar.setMinimumHeight(102)
        player_bar.setMaximumHeight(112)
        pb_lay = QHBoxLayout(player_bar)
        pb_lay.setContentsMargins(20, 10, 20, 10)
        pb_lay.setSpacing(18)

        # Left: Now Playing
        np_w = QWidget()
        np_lay = QVBoxLayout(np_w)
        np_lay.setContentsMargins(0, 2, 0, 2)
        np_lay.setSpacing(3)
        self.state_badge = QLabel("STOPPED")
        self.state_badge.setObjectName("Badge")
        self.state_badge.setSizePolicy(QSizePolicy.Fixed, QSizePolicy.Fixed)
        self.np_title_lbl = ElidedLabel("Nothing Playing")
        self.np_title_lbl.setStyleSheet("font-size: 13px; font-weight: 700; color: #f8fafc;")
        self.np_meta_lbl = ElidedLabel("Double-click an item to play on TV")
        self.np_meta_lbl.setStyleSheet("font-size: 11px; color: #94a3b8;")
        np_lay.addWidget(self.state_badge)
        np_lay.addWidget(self.np_title_lbl)
        np_lay.addWidget(self.np_meta_lbl)
        pb_lay.addWidget(np_w, stretch=3)

        # Center: Transport + Seek Slider
        ctr_w = QWidget()
        ctr_lay = QVBoxLayout(ctr_w)
        ctr_lay.setContentsMargins(0, 0, 0, 0)
        ctr_lay.setSpacing(6)

        t_row = QHBoxLayout()
        t_row.setSpacing(6)
        t_row.addStretch()

        prev_btn = QPushButton()
        prev_btn.setObjectName("IconBtn")
        prev_btn.setIcon(make_icon("prev", "#cbd5e1", 16))
        prev_btn.setToolTip("Previous Episode")
        prev_btn.clicked.connect(self._cmd_prev)

        b30_btn = QPushButton("-30s")
        b30_btn.setObjectName("GhostBtn")
        b30_btn.clicked.connect(lambda: self._cmd_skip(-30))

        self.play_btn = QPushButton()
        self.play_btn.setObjectName("PlayCircle")
        self.play_btn.setIcon(make_icon("play", "#ffffff", 18))
        self.play_btn.setIconSize(QSize(18, 18))
        self.play_btn.setToolTip("Play / Pause (Space)")
        self.play_btn.clicked.connect(self._cmd_play_pause)

        stop_btn = QPushButton()
        stop_btn.setObjectName("IconBtn")
        stop_btn.setIcon(make_icon("stop", "#cbd5e1", 15))
        stop_btn.setToolTip("Stop")
        stop_btn.clicked.connect(self._cmd_stop)

        f30_btn = QPushButton("+30s")
        f30_btn.setObjectName("GhostBtn")
        f30_btn.clicked.connect(lambda: self._cmd_skip(30))

        next_btn = QPushButton()
        next_btn.setObjectName("IconBtn")
        next_btn.setIcon(make_icon("next", "#cbd5e1", 16))
        next_btn.setToolTip("Next Episode")
        next_btn.clicked.connect(self._cmd_next)

        f90_btn = QPushButton("+90s")
        f90_btn.setObjectName("GhostBtn")
        f90_btn.setStyleSheet("color: #38bdf8;")
        f90_btn.setToolTip("Skip Intro (+90s)")
        f90_btn.clicked.connect(lambda: self._cmd_skip(90))

        jump_btn = QPushButton("Jump")
        jump_btn.setObjectName("GhostBtn")
        jump_btn.clicked.connect(self._prompt_jump)

        for w in (prev_btn, b30_btn, self.play_btn, stop_btn, f30_btn, next_btn, f90_btn, jump_btn):
            t_row.addWidget(w)
        t_row.addStretch()
        ctr_lay.addLayout(t_row)

        s_row = QHBoxLayout()
        s_row.setSpacing(10)
        self.rel_lbl = QLabel("00:00:00")
        self.rel_lbl.setStyleSheet("font-family: Consolas; font-size: 11px; color: #94a3b8;")
        self.seek_slider = ClickableSlider(Qt.Horizontal)
        self.seek_slider.setRange(0, 100)
        self.seek_slider.sliderPressed.connect(self._on_seek_press)
        self.seek_slider.sliderMoved.connect(self._on_seek_drag)
        self.seek_slider.sliderReleased.connect(self._on_seek_release)
        self.dur_lbl = QLabel("00:00:00")
        self.dur_lbl.setStyleSheet("font-family: Consolas; font-size: 11px; color: #94a3b8;")
        s_row.addWidget(self.rel_lbl)
        s_row.addWidget(self.seek_slider, stretch=1)
        s_row.addWidget(self.dur_lbl)
        ctr_lay.addLayout(s_row)
        pb_lay.addWidget(ctr_w, stretch=5)

        # Right: Subtitles & Volume
        rt_w = QWidget()
        rt_lay = QVBoxLayout(rt_w)
        rt_lay.setContentsMargins(0, 4, 0, 4)
        rt_lay.setSpacing(8)

        sub_row = QHBoxLayout()
        sub_row.setSpacing(6)
        sub_row.addStretch()
        self.tracks_btn = QPushButton("Tracks / Sub")
        self.tracks_btn.setObjectName("GhostBtn")
        self.tracks_btn.setToolTip("Audio Track, Subtitle Track & Size (LG TV Remote / Menu)")
        self.tracks_btn.clicked.connect(self._open_tv_remote_dialog)
        self.sub_btn = QPushButton("CC: ON")
        self.sub_btn.setObjectName("PillToggle")
        self.sub_btn.setProperty("active", "true")
        self.sub_btn.clicked.connect(self._cmd_toggle_sub)
        sub_row.addWidget(self.tracks_btn)
        sub_row.addWidget(self.sub_btn)
        rt_lay.addLayout(sub_row)

        vol_row = QHBoxLayout()
        vol_row.setSpacing(6)
        vol_row.addStretch()
        self.mute_btn = QPushButton()
        self.mute_btn.setObjectName("IconBtn")
        self.mute_btn.setIcon(make_icon("volume", "#cbd5e1", 16))
        self.mute_btn.clicked.connect(self._cmd_toggle_mute)

        self.vol_slider = ClickableSlider(Qt.Horizontal)
        self.vol_slider.setObjectName("VolSlider")
        self.vol_slider.setRange(0, 100)
        self.vol_slider.setValue(15)
        self.vol_slider.setMinimumWidth(80)
        self.vol_slider.setMaximumWidth(140)
        self.vol_slider.valueChanged.connect(lambda v: self.vol_lbl.setText(f"{v}%"))
        self.vol_slider.sliderReleased.connect(self._cmd_set_volume)

        self.vol_lbl = QLabel("15%")
        self.vol_lbl.setFixedWidth(34)
        self.vol_lbl.setStyleSheet("font-family: Consolas; font-size: 11px; color: #94a3b8;")
        vol_row.addWidget(self.mute_btn)
        vol_row.addWidget(self.vol_slider)
        vol_row.addWidget(self.vol_lbl)
        rt_lay.addLayout(vol_row)
        pb_lay.addWidget(rt_w, stretch=2)

        root_layout.addWidget(player_bar)

        # ---------------- Native Bottom Status Bar ----------------
        sbar = QStatusBar()
        self.setStatusBar(sbar)
        self.status_lbl = QLabel("Ready")
        self.dms_lbl = QLabel("DLNA Media Server: Starting...")
        sbar.addWidget(self.status_lbl, 1)
        sbar.addPermanentWidget(self.dms_lbl)

    # ------------------------------------------------------------------ Drag & Drop
    def dragEnterEvent(self, event: QDragEnterEvent) -> None:
        if event.mimeData().hasUrls():
            event.acceptProposedAction()

    def dropEvent(self, event: QDropEvent) -> None:
        m3us: list[str] = []
        vids: list[str] = []
        for u in event.mimeData().urls():
            p = Path(u.toLocalFile())
            if not p.is_file():
                continue
            if p.suffix.lower() in (".m3u", ".m3u8"):
                m3us.append(str(p))
            elif p.suffix.lower() in VIDEO_EXTS:
                vids.append(str(p))
        for m in m3us:
            self._load_m3u_file(m)
        if vids:
            self._add_local_files(vids, replace=False, play_first=False)

    # ------------------------------------------------------------------ Context Menus
    def _on_playlist_context_menu(self, pos) -> None:
        item = self.pl_list.itemAt(pos)
        if item is not None:
            self.pl_list.setCurrentItem(item)
        m = QMenu(self)
        m.addAction("Rename Playlist...", self._rename_playlist_tab)
        m.addAction("Save as .m3u...", self._save_m3u)
        m.addAction("Append .m3u...", self._append_m3u_to_active)
        m.addSeparator()
        m.addAction("Close Playlist", self._close_playlist_tab)
        m.exec(self.pl_list.mapToGlobal(pos))

    def _on_table_context_menu(self, pos) -> None:
        row = self.table.rowAt(pos.y())
        m = QMenu(self)
        if row >= 0:
            if not self.table.selectionModel().isRowSelected(row):
                self.table.selectRow(row)
            idxs = self._selected_indices()
            ep_idx = idxs[0] if idxs else -1
            ep = self.episodes[ep_idx] if 0 <= ep_idx < len(self.episodes) else None
            saved = self._get_saved_pos(ep.url) if ep else 0
            if ep and saved >= 10:
                m.addAction(f"Resume on TV ({cp.format_hms(saved)})", self._play_selected)
                m.addAction("Play from Beginning (00:00)", lambda idx1=ep.index: self._play_index(idx1, from_start=True))
            else:
                m.addAction("Play on TV", self._play_selected)
            m.addSeparator()
            m.addAction("Move Up", lambda: self._move_selected(-1))
            m.addAction("Move Down", lambda: self._move_selected(1))
            m.addAction("Edit Title / URL...", self._edit_selected)
            m.addAction("Remove", self._remove_selected)
        else:
            m.addAction("Add Network URL...", self._add_url_only)
            m.addAction("Add Local File(s)...", self._add_files_only)
        m.exec(self.table.viewport().mapToGlobal(pos))

    def _rebuild_recent_menu(self) -> None:
        self.recent_menu.clear()
        valid = [p for p in self.recent_playlists if Path(p).is_file()]
        if not valid:
            act = self.recent_menu.addAction("(Empty)")
            act.setEnabled(False)
        else:
            for p in valid:
                self.recent_menu.addAction(Path(p).name, lambda path=p: self._load_m3u_file(path))

    # ------------------------------------------------------------------ Backend & Sync
    def log(self, msg: str) -> None:
        self.signals.log_msg.emit(msg)

    def _append_log(self, msg: str) -> None:
        stamp = time.strftime("%H:%M:%S")
        self._log_lines.append(f"[{stamp}] {msg}")
        if len(self._log_lines) > 300:
            self._log_lines = self._log_lines[-300:]
        self.status_lbl.setText(msg)

    def _start_server_backend(self) -> None:
        lan_ip = cp.get_lan_ip_for(None)
        self.dms = cp.MediaServerConfig(
            server_name="LG-Cast",
            playlist_title=self.playlist_title,
            episodes=self.episodes,
            base_url=f"http://{lan_ip}:8765",
            meta_cache=self.meta_cache,
        )
        self.proxy_app = cp.ConcurrentProxyApp(
            dms=self.dms,
            connections=self.connections,
            chunk_bytes=int(self.chunk_mb * 1024 * 1024),
        )
        self.srv_thread = cp.AsyncServerThread(self.proxy_app, "0.0.0.0", 8765)
        actual_port = self.srv_thread.start()
        self.base_url = f"http://{lan_ip}:{actual_port}"
        self.dms.base_url = self.base_url

        self.advertiser = cp.SSDPAdvertiser(self.dms, lan_ip)
        self.advertiser.start()

        self.dms_lbl.setText(f"DLNA Server: {lan_ip}:{actual_port}  •  LG-Cast")
        self.log(f"Media Server ready at {self.base_url}")

    def _sync_playlist_to_backend(self) -> None:
        for tab in self.playlists:
            tab.episodes = [
                cp.Episode(index=i, title=ep.title, url=ep.url, ext=ep.ext, mime_type=ep.mime_type)
                for i, ep in enumerate(tab.episodes, 1)
            ]
        if self.dms:
            groups = [cp.PlaylistGroup(pl_id=t.pl_id, title=t.title, episodes=t.episodes) for t in self.playlists]
            self.dms.update_playlists(groups, active_pl_id=self.playing_pl_id or self.view_pl_id)
        if self.srv_thread:
            self.srv_thread.notify_cds_change()
        if self.ctrl:
            ptab = self._tab_by_id(self.playing_pl_id) or self._view_tab()
            self.ctrl.update_episodes(ptab.episodes, pl_id=ptab.pl_id)
        self._refresh_playlists_box()
        self._refresh_tree()

    def _refresh_playlists_box(self) -> None:
        self.pl_list.blockSignals(True)
        self.pl_list.clear()
        is_playing = self.current_state in ("PLAYING", "PAUSED_PLAYBACK", "LG_TRANSITIONING", "TRANSITIONING")
        sel_row = 0
        for idx, tab in enumerate(self.playlists):
            active = is_playing and tab.pl_id == self.playing_pl_id
            item = QListWidgetItem(f"{tab.title} ({len(tab.episodes)})")
            if active:
                item.setIcon(make_icon("play", "#f43f5e", 13))
            self.pl_list.addItem(item)
            if tab.pl_id == self.view_pl_id:
                sel_row = idx
        if self.playlists:
            self.pl_list.setCurrentRow(sel_row)
        self.pl_list.blockSignals(False)
        self.pls_hdr_lbl.setText(f"PLAYLISTS ({len(self.playlists)})")

    def _on_playlist_row_changed(self, row: int) -> None:
        if 0 <= row < len(self.playlists):
            chosen = self.playlists[row]
            if chosen.pl_id != self.view_pl_id:
                self.view_pl_id = chosen.pl_id
                self._refresh_tree()

    def _refresh_tree(self) -> None:
        self._last_highlighted_idx = -1
        self._last_playing_flag = False
        q = self.search_edit.text().strip().lower()
        cur_idx = self.ctrl.current_idx if self.ctrl else (self._restored_ep_idx if self.playing_pl_id == self.view_pl_id else -1)

        visible = [ep for ep in self.episodes if not q or q in ep.title.lower()]
        self.table.setUpdatesEnabled(False)
        self.table.setRowCount(len(visible))
        for r, ep in enumerate(visible):
            is_cur = (
                self.playing_pl_id == self.view_pl_id
                and (ep.index - 1 == cur_idx)
            )
            num_item = QTableWidgetItem(f"▶ {ep.index}" if is_cur else str(ep.index))
            num_item.setTextAlignment(Qt.AlignCenter)
            num_item.setData(Qt.UserRole, ep.index)

            title_item = QTableWidgetItem(ep.title)
            src_type = "Local" if cp.is_local_source(ep.url) else "Stream"
            fmt = ep.ext.lstrip(".").upper() or "MKV"
            saved = self._get_saved_pos(ep.url)
            pos_txt = f" • {cp.format_hms(saved)}" if saved >= 10 else ""
            fmt_item = QTableWidgetItem(f"{src_type} • {fmt}{pos_txt}")
            fmt_item.setTextAlignment(Qt.AlignCenter)

            if is_cur:
                hi = QColor("#351925")
                fg = QColor("#fda4af")
                for cell in (num_item, title_item, fmt_item):
                    cell.setBackground(hi)
                    cell.setForeground(fg)

            self.table.setItem(r, 0, num_item)
            self.table.setItem(r, 1, title_item)
            self.table.setItem(r, 2, fmt_item)
        self.table.setUpdatesEnabled(True)

        self.pl_title_lbl.setText(self.playlist_title)
        n = len(self.episodes)
        self.pl_sub_lbl.setText(f"{n} {'item' if n == 1 else 'items'}  •  Shared to LG TV Media Player under 'LG-Cast'")

    def _update_tree_highlight(self) -> None:
        cur_idx = self.ctrl.current_idx if self.ctrl else -1
        is_playing = (
            self.playing_pl_id == self.view_pl_id
            and self.current_state in ("PLAYING", "PAUSED_PLAYBACK", "LG_TRANSITIONING", "TRANSITIONING")
        )
        if cur_idx == self._last_highlighted_idx and is_playing == self._last_playing_flag:
            return
        self._last_highlighted_idx = cur_idx
        self._last_playing_flag = is_playing

        for r in range(self.table.rowCount()):
            num_item = self.table.item(r, 0)
            if not num_item:
                continue
            ep_idx = num_item.data(Qt.UserRole)
            active = is_playing and (ep_idx - 1 == cur_idx)
            num_item.setText(f"▶ {ep_idx}" if active else str(ep_idx))
            for c in range(3):
                cell = self.table.item(r, c)
                if not cell:
                    continue
                if active:
                    cell.setBackground(QColor("#351925"))
                    cell.setForeground(QColor("#fda4af"))
                else:
                    cell.setData(Qt.BackgroundRole, None)
                    cell.setData(Qt.ForegroundRole, None)

    # ------------------------------------------------------------------ Config & Restore
    def _restore_window_geometry(self) -> None:
        geom = self.config.get("geometry")
        if isinstance(geom, list) and len(geom) == 4:
            self.setGeometry(*geom)
        else:
            self.resize(1160, 720)
        spl = self.config.get("splitter")
        if isinstance(spl, list) and len(spl) == 2:
            self.splitter.setSizes(spl)

    def _save_config(self) -> None:
        open_paths = [t.file_path for t in self.playlists if t.file_path and Path(t.file_path).is_file()]
        saved_tabs = [
            {
                "title": t.title,
                "file_path": t.file_path,
                "items": [
                    {"title": ep.title, "url": ep.url, "ext": ep.ext, "mime_type": ep.mime_type}
                    for ep in t.episodes
                ] if not t.file_path else [],
            }
            for t in self.playlists
            if t.file_path or t.episodes
        ]
        g = self.geometry()
        active_pl = self.playing_pl_id if self.playing_pl_id is not None else self.view_pl_id
        last_pl_idx = next((i for i, t in enumerate(self.playlists) if t.pl_id == active_pl), 0)
        if self.ctrl:
            last_ep_idx = self.ctrl.current_idx
        else:
            last_ep_idx = self._restored_ep_idx
        save_app_config(
            {
                "connections": self.connections,
                "chunk_mb": self.chunk_mb,
                "autoplay": self.autoplay,
                "last_tv_ip": self.selected_device.ip if self.selected_device else self.config.get("last_tv_ip"),
                "ssap_keys": self.ssap_keys,
                "last_pl_idx": last_pl_idx,
                "last_ep_idx": last_ep_idx,
                "positions": self.positions,
                "recent_playlists": self.recent_playlists,
                "open_playlists": open_paths,
                "saved_tabs": saved_tabs,
                "geometry": [g.x(), g.y(), g.width(), g.height()],
                "splitter": self.splitter.sizes(),
            }
        )

    def _record_recent(self, path: str) -> None:
        norm = str(Path(path).resolve())
        self.recent_playlists = [norm] + [p for p in self.recent_playlists if p != norm]
        self.recent_playlists = self.recent_playlists[:8]
        self._rebuild_recent_menu()
        self._save_config()

    def _load_initial_content(self, target: str | None) -> None:
        saved_tabs = self.config.get("saved_tabs")
        if isinstance(saved_tabs, list) and saved_tabs:
            for entry in saved_tabs:
                fp = entry.get("file_path")
                if fp and Path(fp).is_file():
                    self._load_m3u_file(fp, silent=True)
                elif entry.get("items"):
                    eps = [
                        cp.Episode(
                            index=i,
                            title=it.get("title", f"Item {i}"),
                            url=it["url"],
                            ext=it.get("ext", ".mkv"),
                            mime_type=it.get("mime_type", "video/x-matroska"),
                        )
                        for i, it in enumerate(entry["items"], 1)
                        if isinstance(it, dict) and it.get("url")
                    ]
                    if eps:
                        title = entry.get("title") or f"Playlist {len(self.playlists) + 1}"
                        if len(self.playlists) == 1 and not self.playlists[0].episodes and self.playlists[0].file_path is None:
                            self.playlists[0].title = title
                            self.playlists[0].episodes = eps
                        else:
                            tab = PlaylistTab(pl_id=self._next_pl_id, title=title, file_path=None, episodes=eps)
                            self._next_pl_id += 1
                            self.playlists.append(tab)
                            self.view_pl_id = tab.pl_id
        else:
            for p in self.config.get("open_playlists", []):
                if isinstance(p, str) and Path(p).is_file():
                    self._load_m3u_file(p, silent=True)

        if target:
            if target.lower().startswith(("http://", "https://")):
                self._add_url_async(target, "", play_now=False)
                return
            p = Path(target)
            if p.is_file():
                if p.suffix.lower() in (".m3u", ".m3u8"):
                    self._load_m3u_file(str(p))
                else:
                    self._add_local_files([str(p)], replace=True, play_first=False)
                return

        if self.playlists:
            pl_idx = max(0, min(int(self.config.get("last_pl_idx") or 0), len(self.playlists) - 1))
            restored_tab = self.playlists[pl_idx]
            self.view_pl_id = restored_tab.pl_id
            if restored_tab.episodes:
                ep_idx = max(0, min(self._restored_ep_idx, len(restored_tab.episodes) - 1))
                self._restored_ep_idx = ep_idx
                self.playing_pl_id = restored_tab.pl_id
                ep = restored_tab.episodes[ep_idx]
                entry = self.positions.get(ep.url) or {}
                rel = int(entry.get("rel", 0) or 0)
                dur = int(entry.get("dur", 0) or 0)
                self.current_rel_sec = rel
                self.current_dur_sec = dur
                self.np_title_lbl.setText(ep.title)
                self.np_meta_lbl.setText(f"{restored_tab.title} • {ep.index}/{len(restored_tab.episodes)}")
                if dur > 0:
                    self.seek_slider.setRange(0, dur)
                    self.dur_lbl.setText(cp.format_hms(dur))
                if rel > 0:
                    self.seek_slider.setValue(min(rel, dur) if dur > 0 else rel)
                    self.rel_lbl.setText(cp.format_hms(rel))

        self._sync_playlist_to_backend()

    # ------------------------------------------------------------------ TV Discovery
    def scan_tvs(self) -> None:
        self.tv_combo.blockSignals(True)
        self.tv_combo.clear()
        self.tv_combo.addItem("Scanning network...")
        self.tv_combo.blockSignals(False)
        self.log("Scanning local network for LG DLNA TVs...")
        last_ip = self.config.get("last_tv_ip")

        def _worker() -> None:
            devs = cp.discover_renderers(timeout=3.0)
            if not devs and last_ip:
                dev = cp.fetch_device_info(f"http://{last_ip}:1686/", last_ip)
                if dev:
                    devs = [dev]
            self.signals.tvs_discovered.emit(devs)

        threading.Thread(target=_worker, daemon=True).start()

    def _prompt_manual_ip(self) -> None:
        ip, ok = QInputDialog.getText(self, "Connect by TV IP", "Enter your LG TV IP address (e.g. 10.200.200.16):")
        if not ok or not ip.strip():
            return
        ip = ip.strip()
        self.log(f"Connecting to TV at {ip}...")

        def _worker() -> None:
            devs = cp.discover_renderers(timeout=2.5, target_ip=ip)
            if not devs:
                dev = cp.fetch_device_info(f"http://{ip}:1686/", ip)
                if dev:
                    devs = [dev]
            self.signals.tvs_discovered.emit(devs)

        threading.Thread(target=_worker, daemon=True).start()

    def _apply_discovered_tvs(self, devs: list[cp.DLNADevice]) -> None:
        self.tv_combo.blockSignals(True)
        self.tv_combo.clear()
        if not devs:
            self.tv_combo.addItem("No TV found — click Scan")
            self.tv_combo.blockSignals(False)
            self.log("No DLNA TV found on the local network.")
            return
        self.devices = devs
        for d in devs:
            self.tv_combo.addItem(f"{d.friendly_name} ({d.ip})")
        lg_idx = next((i for i, d in enumerate(devs) if "LG" in d.friendly_name.upper()), 0)
        self.tv_combo.setCurrentIndex(lg_idx)
        self.tv_combo.blockSignals(False)
        self._on_tv_selected()

    def _on_tv_selected(self) -> None:
        idx = self.tv_combo.currentIndex()
        if idx < 0 or idx >= len(self.devices):
            return
        dev = self.devices[idx]
        if self.selected_device and self.selected_device.av_transport_url == dev.av_transport_url:
            return
        self.selected_device = dev
        self.dlna = cp.DLNAClient(dev)
        if self.ctrl:
            self.ctrl.shutdown()
        ptab = self._tab_by_id(self.playing_pl_id) or self._view_tab()
        self.ctrl = cp.PlaylistController(
            episodes=ptab.episodes,
            dlna=self.dlna,
            base_url=self.base_url,
            meta_cache=self.meta_cache,
            autoplay=self.autoplay,
            on_state=lambda s: self.signals.tv_state.emit(s),
            pl_id=ptab.pl_id,
            on_progress=lambda ep, rel, dur, fin: self.signals.progress_updated.emit(ep, rel, dur, fin),
        )
        if self.playing_pl_id == ptab.pl_id and ptab.episodes:
            self.ctrl.set_initial_index(self._restored_ep_idx)
        self.ctrl.start_monitor()
        self._save_config()
        self.log(f"Connected to {dev.friendly_name} ({dev.ip})")
        if dev.ip in self.ssap_keys:
            self.ssap.connect(dev.ip)
        threading.Thread(target=self._fetch_tv_volume, daemon=True).start()

    def _fetch_tv_volume(self) -> None:
        if not self.dlna:
            return
        try:
            vol = self.dlna.get_volume()
            muted = self.dlna.get_mute()
            self.signals.volume_updated.emit(vol, muted)
            sub = self.dlna.get_subtitle()
            if sub is not None:
                self.signals.subtitle_synced.emit(sub)
        except Exception:
            pass

    def _apply_subtitle_sync(self, enabled: bool) -> None:
        self.subs_on = enabled
        self.sub_btn.setText("CC: ON" if enabled else "CC: OFF")
        self.sub_btn.setProperty("active", "true" if enabled else "false")
        self.sub_btn.style().unpolish(self.sub_btn)
        self.sub_btn.style().polish(self.sub_btn)

    def _save_ssap_key(self, ip: str, key: str | None) -> None:
        if key:
            self.ssap_keys[ip] = key
        else:
            self.ssap_keys.pop(ip, None)
        self._save_config()

    def _on_ssap_status(self, st: str, msg: str) -> None:
        self._ssap_status_msg = msg

    def _pair_ssap(self, force_repair: bool = False) -> None:
        if not self._ensure_tv():
            return
        assert self.selected_device is not None
        self.ssap.connect(self.selected_device.ip, force_repair=force_repair)

    def _send_tv_button(self, button: str) -> None:
        if not self._ensure_tv():
            return
        assert self.selected_device is not None
        if self.ssap.state != "PAIRED":
            self.ssap.connect(self.selected_device.ip)
            return
        self.ssap.send_button(button)

    def _open_tv_remote_dialog(self) -> None:
        if not self._ensure_tv():
            return
        TvRemoteDialog(self).exec()

    def _apply_volume(self, vol: int, muted: bool) -> None:
        self.vol_slider.blockSignals(True)
        self.vol_slider.setValue(vol)
        self.vol_slider.blockSignals(False)
        self.vol_lbl.setText(f"{vol}%")
        self.is_muted = muted
        self.mute_btn.setIcon(make_icon("mute" if muted else "volume", "#f59e0b" if muted else "#cbd5e1", 16))

    # ------------------------------------------------------------------ Playlist Operations
    def _selected_indices(self) -> list[int]:
        rows = sorted({idx.row() for idx in self.table.selectionModel().selectedRows()})
        out = []
        for r in rows:
            it = self.table.item(r, 0)
            if it:
                out.append(int(it.data(Qt.UserRole)) - 1)
        return out

    def _open_url_dialog(self) -> None:
        dlg = URLDialog(self, title="Open Network Stream", allow_play_now=True)
        if dlg.exec() == QDialog.Accepted:
            self._add_url_async(dlg.url_edit.text().strip(), dlg.name_edit.text().strip(), play_now=dlg.play_now)

    def _add_url_only(self) -> None:
        dlg = URLDialog(self, title="Add Stream URL to Playlist", allow_play_now=True)
        if dlg.exec() == QDialog.Accepted:
            self._add_url_async(dlg.url_edit.text().strip(), dlg.name_edit.text().strip(), play_now=dlg.play_now)

    def _add_url_async(self, url: str, title: str, play_now: bool) -> None:
        self.log(f"Probing stream URL...")

        def _worker() -> None:
            local = cp.is_local_source(url)
            if local is not None:
                ext, mime = cp.detect_ext_and_mime(str(local))
                ep = cp.Episode(index=1, title=title or local.stem, url=str(local), ext=ext, mime_type=mime)
            else:
                ep, info = cp.build_single_url_episode(url, title_override=title or None)
                self.meta_cache.set_cached(ep.url, info)
            self.signals.url_probed.emit(ep, play_now)

        threading.Thread(target=_worker, daemon=True).start()

    def _on_url_probed(self, ep: cp.Episode, play_now: bool) -> None:
        new_ep = cp.Episode(index=len(self.episodes) + 1, title=ep.title, url=ep.url, ext=ep.ext, mime_type=ep.mime_type)
        self.episodes.append(new_ep)
        self._sync_playlist_to_backend()
        self.log(f"Added: {new_ep.title}")
        if play_now:
            self._play_index(new_ep.index)

    def _open_local_files_play(self) -> None:
        paths, _ = QFileDialog.getOpenFileNames(self, "Select Local Video File(s)", "", VIDEO_FILTER)
        if paths:
            self._add_local_files(paths, replace=False, play_first=True)

    def _add_files_only(self) -> None:
        paths, _ = QFileDialog.getOpenFileNames(self, "Add Local Video File(s)", "", VIDEO_FILTER)
        if paths:
            self._add_local_files(paths, replace=False, play_first=False)

    def _add_local_files(self, paths: list[str], replace: bool, play_first: bool) -> None:
        if replace:
            self.episodes.clear()
        start_num = len(self.episodes) + 1
        for path_str in paths:
            p = Path(path_str)
            ext, mime = cp.detect_ext_and_mime(str(p))
            self.episodes.append(cp.Episode(index=len(self.episodes) + 1, title=p.stem, url=str(p), ext=ext, mime_type=mime))
        if replace and len(paths) == 1:
            self.playlist_title = Path(paths[0]).stem
        self._sync_playlist_to_backend()
        self.log(f"Added {len(paths)} local file(s).")
        if play_first:
            self._play_index(start_num)

    def _open_m3u(self) -> None:
        paths, _ = QFileDialog.getOpenFileNames(self, "Open M3U Playlist(s)", "", M3U_FILTER)
        for p in paths:
            self._load_m3u_file(p)

    def _load_m3u_file(self, path: str, silent: bool = False) -> None:
        try:
            eps = cp.parse_m3u(path)
        except Exception as exc:
            if not silent:
                QMessageBox.critical(self, "Error Loading Playlist", str(exc))
            return
        if not eps:
            if not silent:
                QMessageBox.warning(self, "Empty Playlist", "No playable entries found in this M3U file.")
            return

        norm_path = str(Path(path).resolve())
        title = Path(path).stem
        existing = next((t for t in self.playlists if t.file_path == norm_path), None)
        if existing is not None:
            existing.episodes = eps
            existing.title = title
            self.view_pl_id = existing.pl_id
        elif len(self.playlists) == 1 and not self.playlists[0].episodes and self.playlists[0].file_path is None:
            self.playlists[0].title = title
            self.playlists[0].file_path = norm_path
            self.playlists[0].episodes = eps
            self.view_pl_id = self.playlists[0].pl_id
        else:
            new_tab = PlaylistTab(pl_id=self._next_pl_id, title=title, file_path=norm_path, episodes=eps)
            self._next_pl_id += 1
            self.playlists.append(new_tab)
            self.view_pl_id = new_tab.pl_id

        self._sync_playlist_to_backend()
        if not silent:
            self._record_recent(path)
        self.log(f"Loaded '{title}' ({len(eps)} items)")

    def _append_m3u_to_active(self) -> None:
        path, _ = QFileDialog.getOpenFileName(self, "Append M3U Entries", "", M3U_FILTER)
        if not path:
            return
        try:
            eps = cp.parse_m3u(path)
        except Exception as exc:
            QMessageBox.critical(self, "Error Loading Playlist", str(exc))
            return
        if not eps:
            QMessageBox.warning(self, "Empty Playlist", "No playable entries found.")
            return
        self._view_tab().episodes.extend(eps)
        self._sync_playlist_to_backend()
        self.log(f"Appended {len(eps)} items into '{self.playlist_title}'.")

    def _save_m3u(self) -> None:
        if not self.episodes:
            QMessageBox.information(self, "Empty Playlist", "Add at least one item before saving.")
            return
        path, _ = QFileDialog.getSaveFileName(self, "Save Playlist as M3U", f"{self.playlist_title}.m3u", M3U_FILTER)
        if path:
            cp.save_m3u(path, self.episodes)
            tab = self._view_tab()
            tab.title = Path(path).stem
            tab.file_path = str(Path(path).resolve())
            self._sync_playlist_to_backend()
            self._record_recent(path)
            self.log(f"Saved '{tab.title}.m3u'")

    def _new_playlist(self) -> None:
        new_id = self._next_pl_id
        self._next_pl_id += 1
        tab = PlaylistTab(pl_id=new_id, title=f"Playlist {len(self.playlists) + 1}", file_path=None, episodes=[])
        self.playlists.append(tab)
        self.view_pl_id = tab.pl_id
        self._sync_playlist_to_backend()
        self.log(f"Created '{tab.title}'.")

    def _rename_playlist_tab(self) -> None:
        tab = self._view_tab()
        name, ok = QInputDialog.getText(self, "Rename Playlist", "Playlist name:", text=tab.title)
        if ok and name.strip():
            tab.title = name.strip()
            self._sync_playlist_to_backend()

    def _close_playlist_tab(self) -> None:
        tab = self._view_tab()
        if len(self.playlists) <= 1:
            if tab.episodes and QMessageBox.question(self, "Clear Playlist", "Clear this playlist?") == QMessageBox.Yes:
                tab.episodes.clear()
                tab.title = "Playlist 1"
                tab.file_path = None
                self._sync_playlist_to_backend()
            return
        self.playlists = [t for t in self.playlists if t.pl_id != tab.pl_id]
        self.view_pl_id = self.playlists[0].pl_id
        self._sync_playlist_to_backend()
        self._save_config()
        self.log(f"Closed '{tab.title}'.")

    def _move_selected(self, delta: int) -> None:
        idxs = self._selected_indices()
        if len(idxs) != 1:
            return
        i = idxs[0]
        j = i + delta
        if j < 0 or j >= len(self.episodes):
            return
        self.episodes[i], self.episodes[j] = self.episodes[j], self.episodes[i]
        self._sync_playlist_to_backend()
        self.table.selectRow(j)

    def _edit_selected(self) -> None:
        idxs = self._selected_indices()
        if len(idxs) != 1:
            return
        ep = self.episodes[idxs[0]]
        dlg = URLDialog(self, title="Edit Playlist Item", initial_url=ep.url, initial_name=ep.title, allow_play_now=False)
        if dlg.exec() == QDialog.Accepted:
            new_url = dlg.url_edit.text().strip()
            new_title = dlg.name_edit.text().strip() or ep.title
            ext, mime = cp.detect_ext_and_mime(new_url)
            self.episodes[idxs[0]] = cp.Episode(index=ep.index, title=new_title, url=new_url, ext=ext, mime_type=mime)
            self._sync_playlist_to_backend()
            self.log(f"Updated item #{ep.index}.")

    def _remove_selected(self) -> None:
        idxs = set(self._selected_indices())
        if not idxs:
            return
        self.episodes = [ep for i, ep in enumerate(self.episodes) if i not in idxs]
        self._sync_playlist_to_backend()

    def _clear_playlist(self) -> None:
        if self.episodes and QMessageBox.question(self, "Clear Playlist", "Remove all items from this playlist?") == QMessageBox.Yes:
            self.episodes.clear()
            self._sync_playlist_to_backend()

    # ------------------------------------------------------------------ Playback
    def _ensure_tv(self) -> bool:
        if not self.ctrl or not self.dlna:
            QMessageBox.warning(self, "No TV Connected", "Please select or scan for your LG TV first.")
            return False
        return True

    def _play_selected(self) -> None:
        idxs = self._selected_indices()
        if not idxs:
            if self.episodes:
                self._play_index(1)
            return
        self._play_index(idxs[0] + 1)

    def _get_saved_pos(self, url: str) -> int:
        entry = self.positions.get(url)
        if isinstance(entry, dict):
            return int(entry.get("rel", 0) or 0)
        return 0

    def _on_progress_updated(self, ep: cp.Episode, rel_sec: int, dur_sec: int, finished: bool) -> None:
        if finished or (dur_sec > 0 and rel_sec >= max(0, dur_sec - 25)):
            if self.positions.pop(ep.url, None) is not None:
                self._save_config()
                self._refresh_tree()
            return
        if rel_sec < 6:
            return
        now = time.time()
        prev = self.positions.get(ep.url)
        prev_rel = int(prev.get("rel", 0)) if isinstance(prev, dict) else 0
        self.positions[ep.url] = {"rel": rel_sec, "dur": dur_sec, "ts": now}
        if len(self.positions) > 400:
            oldest = min(self.positions.items(), key=lambda kv: kv[1].get("ts", 0))[0]
            self.positions.pop(oldest, None)
        self._restored_ep_idx = max(0, ep.index - 1)
        if prev is None or abs(rel_sec - prev_rel) >= 15 or (now - self._last_progress_save) >= 8.0:
            self._last_progress_save = now
            self._save_config()

    def _play_index(self, one_based: int, from_start: bool = False) -> None:
        if not self._ensure_tv():
            return
        tab = self._view_tab()
        if one_based < 1 or one_based > len(tab.episodes):
            return
        ep = tab.episodes[one_based - 1]
        if from_start:
            self.positions.pop(ep.url, None)
        resume_sec = 0 if from_start else self._get_saved_pos(ep.url)
        self.playing_pl_id = tab.pl_id
        self._restored_ep_idx = one_based - 1
        self._desired_playing = True
        self._save_config()
        self.np_title_lbl.setText(ep.title)
        self.np_meta_lbl.setText(f"{tab.title} • Connecting...")
        self.state_badge.setText("BUFFERING")
        self.log(f"Casting {ep.title}...")

        def _worker() -> None:
            try:
                assert self.ctrl is not None
                self.ctrl.update_episodes(tab.episodes, pl_id=tab.pl_id)
                if self.dms:
                    self.dms.active_pl_id = tab.pl_id
                self.ctrl.play_episode(one_based, resume_sec=resume_sec)
                self.signals.tree_refresh.emit()
            except Exception as exc:
                self.log(f"Play error: {exc}")

        threading.Thread(target=_worker, daemon=True).start()

    def _cmd_play_pause(self) -> None:
        if not self._ensure_tv():
            return
        cached_state = self.current_state

        def _worker() -> None:
            with self._play_pause_lock:
                try:
                    assert self.ctrl is not None
                    try:
                        live_state = self.ctrl.dlna.get_transport_info().get("state") or cached_state
                    except Exception:
                        live_state = cached_state
                    try:
                        track_loaded = bool(self.ctrl.dlna.get_position_info().get("uri"))
                    except Exception:
                        track_loaded = self.current_dur_sec > 0 or self.current_rel_sec > 0

                    if live_state == "PLAYING":
                        self.ctrl.pause()
                        self._desired_playing = False
                        self.current_state = "PAUSED_PLAYBACK"
                        self.log("Paused.")
                    elif live_state in ("PAUSED_PLAYBACK", "PAUSED"):
                        self.ctrl.resume()
                        self._desired_playing = True
                        self.current_state = "PLAYING"
                        self.log("Resumed.")
                    elif live_state in ("TRANSITIONING", "LG_TRANSITIONING", "BUFFERING") or (
                        track_loaded and live_state not in ("STOPPED", "NO_MEDIA_PRESENT")
                    ):
                        if self._desired_playing:
                            self.ctrl.pause()
                            self._desired_playing = False
                            self.current_state = "PAUSED_PLAYBACK"
                            self.log("Paused.")
                        else:
                            self.ctrl.resume()
                            self._desired_playing = True
                            self.current_state = "PLAYING"
                            self.log("Resumed.")
                    elif self.ctrl.episodes:
                        cur_i = self.ctrl.current_idx
                        ep = self.ctrl.episodes[cur_i] if 0 <= cur_i < len(self.ctrl.episodes) else None
                        saved = self._get_saved_pos(ep.url) if ep else 0
                        self._desired_playing = True
                        self.ctrl.play_episode(cur_i + 1, resume_sec=saved)
                except Exception as exc:
                    self.log(f"Play/Pause error: {exc}")

        threading.Thread(target=_worker, daemon=True).start()

    def _cmd_stop(self) -> None:
        if not self._ensure_tv():
            return
        self._desired_playing = False
        self._save_config()
        threading.Thread(target=lambda: self._safe_run(lambda: self.ctrl.stop(), "Stopped."), daemon=True).start()

    def _cmd_next(self) -> None:
        if not self._ensure_tv():
            return
        threading.Thread(target=lambda: self._safe_run(lambda: self.ctrl.next_episode(), "Next episode"), daemon=True).start()

    def _cmd_prev(self) -> None:
        if not self._ensure_tv():
            return
        threading.Thread(target=lambda: self._safe_run(lambda: self.ctrl.prev_episode(), "Previous episode"), daemon=True).start()

    def _cmd_skip(self, delta_sec: int) -> None:
        if not self._ensure_tv():
            return
        assert self.ctrl is not None
        self.ctrl.skip_by_delta(delta_sec, self.current_rel_sec, self.current_dur_sec, on_log=self.log)

    def _prompt_jump(self) -> None:
        if not self._ensure_tv():
            return
        assert self.ctrl is not None
        val, ok = QInputDialog.getText(
            self,
            "Jump to Time",
            "Enter timestamp (e.g. 05:30, 1:12:00, or seconds):",
            text=cp.format_hms(self.ctrl.effective_rel_sec(self.current_rel_sec)),
        )
        if not ok or not val.strip():
            return
        hms = cp.parse_seek_target(val)
        if not hms:
            QMessageBox.warning(self, "Invalid Time", "Use seconds, MM:SS, or HH:MM:SS.")
            return
        self.ctrl.request_seek(cp.parse_hms(hms), debounce_s=0.05, on_log=self.log)

    def _on_seek_press(self) -> None:
        self.is_seeking = True

    def _on_seek_drag(self, val: int) -> None:
        if self.is_seeking:
            self.rel_lbl.setText(cp.format_hms(val))

    def _on_seek_release(self) -> None:
        self.is_seeking = False
        if not self._ensure_tv():
            return
        assert self.ctrl is not None
        self.ctrl.request_seek(self.seek_slider.value(), debounce_s=0.05, on_log=self.log)

    def _cmd_set_volume(self) -> None:
        if not self._ensure_tv():
            return
        vol = self.vol_slider.value()
        threading.Thread(target=lambda: self._safe_run(lambda: self.dlna.set_volume(vol), f"Volume: {vol}%"), daemon=True).start()

    def _cmd_toggle_mute(self) -> None:
        if not self._ensure_tv():
            return
        new_mute = not self.is_muted
        self.is_muted = new_mute
        self.mute_btn.setIcon(make_icon("mute" if new_mute else "volume", "#f59e0b" if new_mute else "#cbd5e1", 16))
        threading.Thread(
            target=lambda: self._safe_run(lambda: self.dlna.set_mute(new_mute), "Muted" if new_mute else "Unmuted"),
            daemon=True,
        ).start()

    def _cmd_toggle_sub(self) -> None:
        self._cmd_sub(not self.subs_on)

    def _cmd_sub(self, enabled: bool) -> None:
        if not self._ensure_tv():
            return
        self.subs_on = enabled
        self.sub_btn.setText("CC: ON" if enabled else "CC: OFF")
        self.sub_btn.setProperty("active", "true" if enabled else "false")
        self.sub_btn.style().unpolish(self.sub_btn)
        self.sub_btn.style().polish(self.sub_btn)
        threading.Thread(
            target=lambda: self._safe_run(lambda: self.ctrl.set_subtitle(enabled), f"Subtitles {'ON' if enabled else 'OFF'}"),
            daemon=True,
        ).start()

    def _toggle_autoplay_action(self) -> None:
        self.autoplay = self.autoplay_act.isChecked()
        if self.ctrl:
            self.ctrl.autoplay = self.autoplay
        self._save_config()

    def apply_settings(self, connections: int, chunk_mb: float, autoplay: bool) -> None:
        self.connections = connections
        self.chunk_mb = chunk_mb
        self.autoplay = autoplay
        self.autoplay_act.setChecked(autoplay)
        if self.ctrl:
            self.ctrl.autoplay = autoplay
        if self.proxy_app:
            self.proxy_app.set_concurrency(connections, int(chunk_mb * 1024 * 1024))
        self._save_config()
        self.log(f"Settings updated: {connections} connections, {chunk_mb:.1f} MB chunks")

    def _safe_run(self, fn, ok_msg: str) -> None:
        try:
            fn()
            self.log(ok_msg)
        except Exception as exc:
            self.log(f"Error: {exc}")

    # ------------------------------------------------------------------ State Sync
    def _apply_tv_state(self, s: dict) -> None:
        state = s["state"]
        idx = s["current_idx"]
        pl_id = s.get("pl_id") or self.playing_pl_id
        ptab = self._tab_by_id(pl_id)

        # Preserve restored saved position on initial STOPPED/NO_MEDIA_PRESENT poll before first Play
        eff_rel = s["rel_sec"]
        eff_dur = s["dur_sec"]
        eff_rel_str = s["rel_time"]
        eff_dur_str = s["duration"]
        if state in ("STOPPED", "NO_MEDIA_PRESENT") and eff_rel == 0 and ptab and 0 <= idx < len(ptab.episodes):
            ep0 = ptab.episodes[idx]
            entry = self.positions.get(ep0.url)
            if isinstance(entry, dict) and int(entry.get("rel", 0) or 0) > 0:
                eff_rel = int(entry.get("rel", 0) or 0)
                eff_dur = int(entry.get("dur", 0) or 0)
                eff_rel_str = cp.format_hms(eff_rel)
                eff_dur_str = cp.format_hms(eff_dur)

        self.current_state = state
        self.current_rel_sec = eff_rel
        self.current_dur_sec = eff_dur

        buffering = bool(s.get("is_buffering")) or state in ("TRANSITIONING", "LG_TRANSITIONING", "BUFFERING")
        if buffering:
            self.state_badge.setStyleSheet("background-color: #0e2a3a; color: #38bdf8; border-radius: 5px; padding: 2px 8px; font-size: 10px; font-weight: 700;")
            self.play_btn.setIcon(make_icon("pause" if state == "PLAYING" else "play", "#ffffff", 18))
            self.state_badge.setText("BUFFERING ◌")
        elif state in ("PLAYING", "LG_TRANSITIONING"):
            self.state_badge.setStyleSheet("background-color: #132e22; color: #22c55e; border-radius: 5px; padding: 2px 8px; font-size: 10px; font-weight: 700;")
            self.play_btn.setIcon(make_icon("pause", "#ffffff", 18))
            self.state_badge.setText(state)
        elif "PAUSE" in state or "TRANS" in state:
            self.state_badge.setStyleSheet("background-color: #332612; color: #f59e0b; border-radius: 5px; padding: 2px 8px; font-size: 10px; font-weight: 700;")
            self.play_btn.setIcon(make_icon("play", "#ffffff", 18))
            self.state_badge.setText(state)
        else:
            self.state_badge.setStyleSheet("background-color: #1f2738; color: #94a3b8; border-radius: 5px; padding: 2px 8px; font-size: 10px; font-weight: 700;")
            self.play_btn.setIcon(make_icon("play", "#ffffff", 18))
            self.state_badge.setText(state)

        if eff_dur > 0:
            self.seek_slider.setRange(0, eff_dur)
            self.dur_lbl.setText(eff_dur_str)
        if not self.is_seeking:
            self.seek_slider.setValue(min(eff_rel, eff_dur) if eff_dur > 0 else eff_rel)
            self.rel_lbl.setText(eff_rel_str)

        if ptab and 0 <= idx < len(ptab.episodes):
            ep = ptab.episodes[idx]
            cached = self.meta_cache.get_cached(ep.url)
            size_txt = f" • {cached.size / (1024 * 1024):.1f} MB" if cached and cached.size else ""
            self.np_title_lbl.setText(ep.title)
            self.np_meta_lbl.setText(f"{ptab.title} • {ep.index}/{len(ptab.episodes)}{size_txt}")
            self._update_tree_highlight()
            is_playing = state in ("PLAYING", "PAUSED_PLAYBACK", "LG_TRANSITIONING", "TRANSITIONING")
            box_state = (pl_id, is_playing)
            if box_state != self._last_pl_box_state:
                self._last_pl_box_state = box_state
                self._refresh_playlists_box()

    def closeEvent(self, event) -> None:
        self._save_config()
        try:
            self.ssap.disconnect()
        except Exception:
            pass
        if self.ctrl:
            self.ctrl.shutdown()
            try:
                self.ctrl.stop()
            except Exception:
                pass
        if self.advertiser:
            self.advertiser.stop()
        if self.srv_thread:
            self.srv_thread.stop()
        super().closeEvent(event)


def main() -> int:
    app = QApplication(sys.argv)
    app.setStyle("Fusion")
    app.setStyleSheet(APP_QSS)
    target = sys.argv[1] if len(sys.argv) > 1 else None
    win = LGCastWindow(initial_target=target)
    win.show()
    return app.exec()


if __name__ == "__main__":
    raise SystemExit(main())
