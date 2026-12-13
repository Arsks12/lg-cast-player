"""Modal dialogs for URL entry, proxy/playback settings, logs, and TV remote control."""

from __future__ import annotations

from typing import TYPE_CHECKING

from PySide6.QtWidgets import (
    QCheckBox,
    QDialog,
    QDoubleSpinBox,
    QFormLayout,
    QGridLayout,
    QHBoxLayout,
    QLabel,
    QLineEdit,
    QMessageBox,
    QPushButton,
    QSpinBox,
    QTextEdit,
    QVBoxLayout,
    QWidget,
)

from .theme import apply_windows_dark_titlebar

if TYPE_CHECKING:
    from .main_window import LGCastWindow


class URLDialog(QDialog):
    """Dialog to enter a network stream URL and optional display title."""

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
    """Dialog for configuring concurrent aiohttp proxy settings and autoplay."""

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
    """Read-only scrollable viewer of recent activity log messages."""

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
    """LG webOS SSAP remote control dialog for SUB/Audio menus and system caption sizes."""

    def __init__(self, parent: "LGCastWindow") -> None:
        super().__init__(parent)
        self.win = parent
        self.setWindowTitle("TV Tracks, Subtitles & Remote")
        self.setMinimumWidth(420)
        apply_windows_dark_titlebar(self)

        layout = QVBoxLayout(self)
        layout.setContentsMargins(18, 16, 18, 18)
        layout.setSpacing(10)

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

        q_row = QHBoxLayout()
        q_row.setSpacing(6)
        for label, key in (("CC Key", "CC"), ("Audio / SAP", "SAP"), ("Info", "INFO"), ("Menu", "MENU")):
            btn = QPushButton(label)
            btn.clicked.connect(lambda _c=False, k=key: parent._send_tv_button(k))
            q_row.addWidget(btn)
        layout.addLayout(q_row)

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

        self.feedback_lbl = QLabel(
            "Tip: Click 'Open TV SUB / Track Bar', then navigate to SUB (Track, Size, Color) or Audio using arrows + OK."
        )
        self.feedback_lbl.setWordWrap(True)
        self.feedback_lbl.setStyleSheet("font-size: 11px; color: #94a3b8;")
        layout.addWidget(self.feedback_lbl)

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
                b.setStyleSheet(
                    "background-color: #222a3c; color: #38bdf8; font-weight: 700; "
                    "border: 1px solid #334155; border-radius: 6px;"
                )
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
