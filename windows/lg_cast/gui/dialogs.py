"""Modal dialogs for URL entry, proxy/playback settings, logs, and TV remote control."""

from __future__ import annotations

from datetime import datetime
import time
from typing import TYPE_CHECKING

from PySide6.QtWidgets import (
    QCheckBox,
    QComboBox,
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

        self.mode_combo = QComboBox()
        self.mode_combo.addItem("LG Media Player (Built-in DLNA)", "DLNA")
        self.mode_combo.addItem("Kodi on LG TV (JSON-RPC)", "KODI")
        self.mode_combo.setCurrentIndex(1 if parent.is_kodi_mode() else 0)

        self.kodi_port_spin = QSpinBox()
        self.kodi_port_spin.setRange(1, 65535)
        self.kodi_port_spin.setValue(parent.kodi_port)

        self.kodi_user_edit = QLineEdit(parent.kodi_user)
        self.kodi_pass_edit = QLineEdit(parent.kodi_pass)
        self.kodi_pass_edit.setEchoMode(QLineEdit.Password)
        self.kodi_pass_edit.setPlaceholderText("Leave empty if none set")

        self.auto_chk = QCheckBox("Auto-play next episode & enable TV Next button")
        self.auto_chk.setChecked(parent.autoplay)

        self.dev_token_edit = QLineEdit(parent.dev_mode_token)
        self.dev_token_edit.setPlaceholderText("Session Token or ResetDevModeSession URL")
        self.dev_token_edit.setClearButtonEnabled(True)
        self.dev_auto_chk = QCheckBox("Auto-renew Dev Mode session every 24h on startup")
        self.dev_auto_chk.setChecked(parent.dev_mode_auto_renew)
        self.dev_status_lbl = QLabel(self._format_dev_status(parent.dev_mode_last_renew))
        self.dev_status_lbl.setStyleSheet("font-size: 11px; color: #94a3b8;")

        form.addRow("Concurrent connections (aiohttp):", self.conn_spin)
        form.addRow("Chunk size (MB):", self.chunk_spin)
        form.addRow("TV Player Mode:", self.mode_combo)
        form.addRow("Kodi HTTP Port:", self.kodi_port_spin)
        form.addRow("Kodi Username:", self.kodi_user_edit)
        form.addRow("Kodi Password:", self.kodi_pass_edit)
        form.addRow("Dev Mode Token:", self.dev_token_edit)
        layout.addLayout(form)

        kodi_hint = QLabel("In Kodi on TV: Settings → Services → Control → Enable 'Allow remote control via HTTP'.")
        kodi_hint.setWordWrap(True)
        kodi_hint.setStyleSheet("font-size: 11px; color: #94a3b8;")
        layout.addWidget(kodi_hint)
        layout.addWidget(self.auto_chk)
        layout.addWidget(self.dev_auto_chk)
        layout.addWidget(self.dev_status_lbl)

        btns = QHBoxLayout()
        test_kodi_btn = QPushButton("Test Kodi HTTP")
        test_kodi_btn.clicked.connect(self._test_kodi)
        self.force_renew_btn = QPushButton("Force Renew")
        self.force_renew_btn.clicked.connect(self._force_renew_dev)
        self.sync_tv_dev_btn = QPushButton("Sync TV App")
        self.sync_tv_dev_btn.clicked.connect(self._sync_tv_dev)
        btns.addWidget(test_kodi_btn)
        btns.addWidget(self.force_renew_btn)
        btns.addWidget(self.sync_tv_dev_btn)
        btns.addStretch()
        cancel_btn = QPushButton("Cancel")
        cancel_btn.clicked.connect(self.reject)
        apply_btn = QPushButton("Apply")
        apply_btn.setObjectName("PrimaryBtn")
        apply_btn.clicked.connect(self._save)
        btns.addWidget(cancel_btn)
        btns.addWidget(apply_btn)
        layout.addLayout(btns)
        parent.signals.dev_renewed.connect(self._on_dev_renewed)
        parent.check_dev_session_async()

    @staticmethod
    def _format_dev_status(ts: float, extra: str = "") -> str:
        if ts <= 0:
            base = "Dev session last renewed: Never"
        else:
            hrs = max(0, int((time.time() - ts) // 3600))
            dt = datetime.fromtimestamp(ts).strftime("%b %d, %H:%M")
            base = f"Dev session last renewed: {dt} ({hrs}h ago)"
        return f"{base} • {extra}" if extra else base

    def _force_renew_dev(self) -> None:
        self.force_renew_btn.setEnabled(False)
        self.force_renew_btn.setText("Renewing...")
        self.win.renew_dev_session_async(self.dev_token_edit.text(), force=True)

    def _sync_tv_dev(self) -> None:
        self.win.sync_tv_dev_mode_app()

    def _on_dev_renewed(self, ok: bool, msg: str) -> None:
        self.force_renew_btn.setEnabled(True)
        self.force_renew_btn.setText("Force Renew")
        if ok:
            self.dev_token_edit.setText(self.win.dev_mode_token)
        self.dev_status_lbl.setText(self._format_dev_status(self.win.dev_mode_last_renew, msg))
        if ok and "Server timer remaining:" not in msg:
            QMessageBox.information(self, "LG Developer Mode", msg)
        elif not ok:
            QMessageBox.warning(self, "LG Developer Mode", msg)

    def closeEvent(self, event) -> None:
        try:
            self.win.signals.dev_renewed.disconnect(self._on_dev_renewed)
        except Exception:
            pass
        super().closeEvent(event)

    def _test_kodi(self) -> None:
        ok, msg = self.win.test_kodi_connection(
            self.kodi_port_spin.value(),
            self.kodi_user_edit.text(),
            self.kodi_pass_edit.text(),
        )
        if ok:
            QMessageBox.information(self, "Kodi Connected", msg)
        else:
            QMessageBox.warning(self, "Kodi Unreachable", msg)

    def _save(self) -> None:
        self.win.apply_settings(
            self.conn_spin.value(),
            self.chunk_spin.value(),
            self.auto_chk.isChecked(),
            player_mode=self.mode_combo.currentData(),
            kodi_port=self.kodi_port_spin.value(),
            kodi_user=self.kodi_user_edit.text(),
            kodi_pass=self.kodi_pass_edit.text(),
            dev_mode_token=self.dev_token_edit.text(),
            dev_mode_auto_renew=self.dev_auto_chk.isChecked(),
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
    """LG webOS SSAP / Kodi JSON-RPC remote dialog for tracks, subtitles, and navigation."""

    def __init__(self, parent: "LGCastWindow") -> None:
        super().__init__(parent)
        self.win = parent
        self.is_kodi = parent.is_kodi_mode()
        self.setWindowTitle("Kodi Tracks, Subtitles & Remote" if self.is_kodi else "TV Tracks, Subtitles & Remote")
        self.setMinimumWidth(440)
        apply_windows_dark_titlebar(self)

        layout = QVBoxLayout(self)
        layout.setContentsMargins(18, 16, 18, 18)
        layout.setSpacing(10)

        hdr = QHBoxLayout()
        hdr_left = QVBoxLayout()
        hdr_left.setSpacing(2)
        title = QLabel("Kodi Tracks & Subtitles" if self.is_kodi else "TV Tracks, Subtitles & Remote")
        title.setStyleSheet("font-size: 15px; font-weight: 700; color: #f8fafc;")
        dev_ip = parent.selected_device.ip if parent.selected_device else "?"
        self.status_lbl = QLabel(
            f"Kodi JSON-RPC ({dev_ip}:{parent.kodi_port})" if self.is_kodi else "Pair once to control TV SUB / Audio menus"
        )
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
        cc_prefix = "Kodi Sub" if self.is_kodi else "DLNA CC"
        self.cc_btn = QPushButton(f"{cc_prefix}: {'ON' if parent.subs_on else 'OFF'}")
        self.cc_btn.setObjectName("PillToggle")
        self.cc_btn.setProperty("active", "true" if parent.subs_on else "false")
        self.cc_btn.clicked.connect(self._on_cc_toggle)

        open_bar = QPushButton("Show Kodi OSD" if self.is_kodi else "Open TV SUB / Track Bar (Down)")
        open_bar.setObjectName("PrimaryBtn")
        open_bar.clicked.connect(lambda: parent._send_kodi_input("MENU") if self.is_kodi else parent._send_tv_button("DOWN"))
        top_row.addWidget(self.cc_btn, stretch=1)
        top_row.addWidget(open_bar, stretch=2)
        layout.addLayout(top_row)

        if self.is_kodi:
            kodi_box = QFormLayout()
            kodi_box.setSpacing(8)
            self.audio_combo = QComboBox()
            self.audio_combo.addItem("Loading audio tracks...", -1)
            self.audio_combo.activated.connect(self._on_kodi_audio_selected)

            self.sub_combo = QComboBox()
            self.sub_combo.addItem("Loading subtitle tracks...", -1)
            self.sub_combo.activated.connect(self._on_kodi_sub_selected)

            kodi_box.addRow("Audio Track:", self.audio_combo)
            kodi_box.addRow("Subtitle Track:", self.sub_combo)
            layout.addLayout(kodi_box)

            k_act_row = QHBoxLayout()
            k_act_row.setSpacing(8)
            launch_kodi_btn = QPushButton("Launch Kodi on TV")
            launch_kodi_btn.clicked.connect(parent.launch_kodi_on_tv)
            ref_kodi_btn = QPushButton("Refresh Tracks")
            ref_kodi_btn.clicked.connect(parent.refresh_kodi_tracks)
            k_act_row.addWidget(launch_kodi_btn, stretch=1)
            k_act_row.addWidget(ref_kodi_btn, stretch=1)
            layout.addLayout(k_act_row)
        else:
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
            "Select Audio / Subtitle tracks above or use Kodi D-Pad below."
            if self.is_kodi
            else "Tip: Click 'Open TV SUB / Track Bar', then navigate to SUB (Track, Size, Color) or Audio using arrows + OK."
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
            (2, 2, "Home" if self.is_kodi else "Exit", "HOME" if self.is_kodi else "EXIT", False),
        ]
        for r, c, txt, key, is_ok in dpad_specs:
            b = QPushButton(txt)
            b.setMinimumHeight(34)
            if is_ok:
                b.setStyleSheet(
                    "background-color: #222a3c; color: #38bdf8; font-weight: 700; "
                    "border: 1px solid #334155; border-radius: 6px;"
                )
            b.clicked.connect(
                lambda _c=False, k=key: parent._send_kodi_input(k) if self.is_kodi else parent._send_tv_button(k)
            )
            grid.addWidget(b, r, c)
        layout.addLayout(grid)

        parent.signals.ssap_status.connect(self._update_status)
        parent.signals.subtitle_synced.connect(self._update_cc)
        parent.signals.toast_msg.connect(self._on_toast)
        if self.is_kodi:
            parent.signals.kodi_tracks_updated.connect(self._apply_kodi_tracks)
            parent.refresh_kodi_tracks()

        self._update_status(parent.ssap.state, parent._ssap_status_msg)
        if parent.ssap.state == "DISCONNECTED" and parent.selected_device:
            parent._pair_ssap()

    @staticmethod
    def _fmt_track(idx: int, t: dict, is_audio: bool) -> str:
        name = str(t.get("name") or "").strip() or (f"Track {idx + 1}" if is_audio else f"Subtitle {idx + 1}")
        lang = str(t.get("language") or "").strip()
        parts = [name]
        if lang and lang.lower() not in name.lower():
            parts.append(f"[{lang.upper()}]")
        if is_audio:
            codec = str(t.get("codec") or "").upper()
            ch = int(t.get("channels") or 0)
            meta = " ".join(x for x in (codec, f"{ch}ch" if ch > 0 else "") if x)
            if meta:
                parts.append(f"({meta})")
        elif t.get("isforced"):
            parts.append("(Forced)")
        return " ".join(parts)

    def _apply_kodi_tracks(self, st: dict | None) -> None:
        if not self.is_kodi:
            return
        self.audio_combo.blockSignals(True)
        self.sub_combo.blockSignals(True)
        self.audio_combo.clear()
        self.sub_combo.clear()
        if not st:
            self.audio_combo.addItem("Play a video in Kodi first", -1)
            self.sub_combo.addItem("Play a video in Kodi first", -1)
        else:
            auds = st.get("audio_tracks") or []
            cur_a = st.get("active_audio_idx", -1)
            sel_a = 0
            for i, t in enumerate(auds):
                t_idx = int(t.get("index", i))
                self.audio_combo.addItem(self._fmt_track(t_idx, t, True), t_idx)
                if t_idx == cur_a:
                    sel_a = i
            if auds:
                self.audio_combo.setCurrentIndex(sel_a)
            else:
                self.audio_combo.addItem("No audio tracks", -1)

            subs = st.get("subtitle_tracks") or []
            cur_s = st.get("active_sub_idx", -1)
            enabled = bool(st.get("subtitle_enabled", False))
            self.sub_combo.addItem("OFF (Disable Subtitles)", -999)
            sel_s = 0
            for i, t in enumerate(subs):
                t_idx = int(t.get("index", i))
                self.sub_combo.addItem(self._fmt_track(t_idx, t, False), t_idx)
                if enabled and t_idx == cur_s:
                    sel_s = i + 1
            self.sub_combo.setCurrentIndex(sel_s)
            self._update_cc(enabled)
        self.audio_combo.blockSignals(False)
        self.sub_combo.blockSignals(False)

    def _on_kodi_audio_selected(self, row: int) -> None:
        idx = self.audio_combo.itemData(row)
        if idx is not None and int(idx) >= 0:
            self.win.select_kodi_audio_track(int(idx))

    def _on_kodi_sub_selected(self, row: int) -> None:
        idx = self.sub_combo.itemData(row)
        if idx is None:
            return
        if int(idx) == -999:
            self.win._cmd_sub(False)
        elif int(idx) >= 0:
            self.win.select_kodi_subtitle_track(int(idx))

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
        prefix = "Kodi Sub" if self.is_kodi else "DLNA CC"
        self.cc_btn.setText(f"{prefix}: {'ON' if enabled else 'OFF'}")
        self.cc_btn.setProperty("active", "true" if enabled else "false")
        self.cc_btn.style().unpolish(self.cc_btn)
        self.cc_btn.style().polish(self.cc_btn)

    def _update_status(self, st: str, msg: str) -> None:
        if not self.is_kodi:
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
            if self.is_kodi:
                self.win.signals.kodi_tracks_updated.disconnect(self._apply_kodi_tracks)
        except Exception:
            pass
        super().closeEvent(event)
