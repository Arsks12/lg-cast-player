"""Kodi JSON-RPC HTTP client duck-typed to match DLNAClient for PlaylistController."""

from __future__ import annotations

import base64
import json
import threading
import time
import urllib.error
import urllib.request
from typing import Callable

from .models import format_hms, parse_hms


class KodiClient:
    """Control Kodi on LG webOS TV (or LAN) via HTTP JSON-RPC (/jsonrpc)."""

    def __init__(
        self,
        ip: str,
        port: int = 8080,
        username: str = "kodi",
        password: str = "",
        ensure_running: Callable[[], None] | None = None,
        on_log: Callable[[str], None] | None = None,
    ) -> None:
        self.ip = ip.strip()
        self.port = int(port)
        self.username = username
        self.password = password
        self._ensure_running = ensure_running
        self._on_log = on_log or (lambda _m: None)
        self._seq = 0
        self._lock = threading.Lock()
        self._auth_required = False
        self._pending_uri: str | None = None
        self._last_opened_uri: str | None = None
        self._pending_queue_uris: list[str] = []
        self._pending_queue_idx: int = 0
        self._synced_queue_uris: list[str] = []
        self._opening_grace_until = 0.0
        self._poll_cache_ts = 0.0
        self._cached_transport = {"state": "STOPPED", "status": "OK"}
        self._cached_position = {"rel_time": "00:00:00", "duration": "00:00:00", "uri": ""}

    def update_credentials(self, port: int, username: str, password: str) -> None:
        self.port = max(1, min(65535, int(port)))
        self.username = (username or "").strip() or "kodi"
        self.password = password or ""
        self._auth_required = False

    def _endpoint(self) -> str:
        return f"http://{self.ip}:{self.port}/jsonrpc"

    def _auth_header(self, force_basic: bool) -> str | None:
        u = (self.username or "").strip()
        p = self.password or ""
        if not force_basic and not self._auth_required and not p and u in ("", "kodi"):
            return None
        raw = f"{u or 'kodi'}:{p}".encode("utf-8")
        return "Basic " + base64.b64encode(raw).decode("ascii")

    def _post_json(self, body_obj, timeout: float = 4.5):
        data = json.dumps(body_obj).encode("utf-8")
        url = self._endpoint()
        force_auth = self._auth_required
        for attempt in range(2):
            headers = {"Content-Type": "application/json; charset=utf-8"}
            auth = self._auth_header(force_auth)
            if auth:
                headers["Authorization"] = auth
            req = urllib.request.Request(url, data=data, headers=headers, method="POST")
            try:
                with urllib.request.urlopen(req, timeout=timeout) as resp:
                    raw = resp.read().decode("utf-8", "replace")
                    if not raw.strip():
                        raise RuntimeError("Empty response from Kodi JSON-RPC")
                    return json.loads(raw)
            except urllib.error.HTTPError as exc:
                if exc.code == 401 and attempt == 0 and not force_auth:
                    self._auth_required = True
                    force_auth = True
                    continue
                if exc.code == 401:
                    raise RuntimeError("Kodi HTTP 401 Unauthorized — check username/password in Settings") from exc
                raise RuntimeError(f"Kodi HTTP {exc.code}") from exc
        raise RuntimeError("Kodi JSON-RPC request failed")

    def _rpc(self, method: str, params: dict | None = None, timeout: float = 4.5):
        with self._lock:
            self._seq += 1
            rid = self._seq
        payload: dict = {"jsonrpc": "2.0", "method": method, "id": rid}
        if params is not None:
            payload["params"] = params
        res = self._post_json(payload, timeout=timeout)
        if isinstance(res, dict) and "error" in res:
            err = res["error"] or {}
            raise RuntimeError(err.get("message") or "Kodi JSON-RPC error")
        return res.get("result") if isinstance(res, dict) else None

    def _rpc_batch(self, calls: list[tuple[str, dict | None]], timeout: float = 4.5) -> list[dict]:
        batch = []
        with self._lock:
            for method, params in calls:
                self._seq += 1
                obj: dict = {"jsonrpc": "2.0", "method": method, "id": self._seq}
                if params is not None:
                    obj["params"] = params
                batch.append(obj)
        res = self._post_json(batch, timeout=timeout)
        return res if isinstance(res, list) else []

    def ping(self, timeout: float = 1.5) -> bool:
        try:
            return self._rpc("JSONRPC.Ping", timeout=timeout) == "pong"
        except Exception:
            return False

    def _active_player_id(self) -> int | None:
        players = self._rpc("Player.GetActivePlayers", timeout=3.0)
        if not isinstance(players, list):
            return None
        first_pid: int | None = None
        for p in players:
            if not isinstance(p, dict):
                continue
            pid = p.get("playerid")
            if pid is None:
                continue
            if p.get("type") == "video":
                return int(pid)
            if first_pid is None:
                first_pid = int(pid)
        return first_pid

    def _invalidate_poll(self) -> None:
        self._poll_cache_ts = 0.0

    # ---------------- DLNAClient-compatible playback methods ----------------

    def set_av_transport_uri(self, uri: str, title: str, mime_type: str, size: int | None = None) -> None:
        self._pending_uri = uri
        self._last_opened_uri = uri
        self._invalidate_poll()

    def set_playlist_queue(self, uris: list[str], start_zero_idx: int) -> None:
        self._pending_queue_uris = list(uris)
        self._pending_queue_idx = max(0, min(int(start_zero_idx), max(0, len(uris) - 1)))

    def should_stop_before_play(self) -> bool:
        uris = self._pending_queue_uris
        if not uris:
            return True
        if not self.ping(timeout=1.2):
            return False
        return not self._is_kodi_queue_matching(uris)

    def _is_kodi_queue_matching(self, uris: list[str]) -> bool:
        if not uris or self._synced_queue_uris != uris:
            return False
        try:
            res = self._rpc("Playlist.GetItems", {"playlistid": 1, "properties": ["file"]})
            items = (res or {}).get("items") if isinstance(res, dict) else None
            if not isinstance(items, list) or len(items) != len(uris):
                return False
            return all((it or {}).get("file") == u for it, u in zip(items, uris))
        except Exception:
            return False

    def sync_playlist_queue(self, uris: list[str]) -> None:
        if not uris or not self._synced_queue_uris or self._synced_queue_uris == uris:
            return
        if not self.ping(timeout=1.2):
            return
        n = len(self._synced_queue_uris)
        if len(uris) > n and uris[:n] == self._synced_queue_uris:
            tail = [{"file": u} for u in uris[n:]]
            try:
                self._rpc("Playlist.Add", {"playlistid": 1, "item": tail})
                self._synced_queue_uris = list(uris)
            except Exception:
                pass

    def _ensure_kodi_playlist_matches(self, uris: list[str]) -> bool:
        if not uris:
            return False
        if self._is_kodi_queue_matching(uris):
            return True

        if self._active_player_id() is not None:
            try:
                pid = self._active_player_id()
                if pid is not None:
                    self._rpc("Player.Stop", {"playerid": pid})
            except Exception:
                pass
            for _ in range(8):
                time.sleep(0.12)
                if self._active_player_id() is None:
                    break

        self._rpc("Playlist.Clear", {"playlistid": 1})
        for _ in range(5):
            try:
                props = self._rpc("Playlist.GetProperties", {"playlistid": 1, "properties": ["size"]})
                if isinstance(props, dict) and int(props.get("size", 0)) == 0:
                    break
                self._rpc("Playlist.Remove", {"playlistid": 1, "position": 0})
                self._rpc("Playlist.Clear", {"playlistid": 1})
            except Exception:
                break
            time.sleep(0.1)

        items = [{"file": u} for u in uris]
        self._rpc("Playlist.Add", {"playlistid": 1, "item": items}, timeout=15.0)
        self._synced_queue_uris = list(uris)
        return True

    def set_next_av_transport_uri(self, uri: str, title: str, mime_type: str, size: int | None = None) -> None:
        # Handled automatically by PlaylistController + Kodi playlistid=1.
        pass

    def play(self) -> None:
        to_open = self._pending_uri
        if to_open:
            self._pending_uri = None
            if not self.ping():
                if self._ensure_running is not None:
                    self._ensure_running()
                if not self.ping():
                    raise RuntimeError(
                        f"Kodi not responding at {self.ip}:{self.port}. "
                        f"In Kodi on TV: Settings → Services → Control → enable 'Allow remote control via HTTP' (port {self.port})."
                    )
            self._opening_grace_until = time.time() + 5.0
            self._invalidate_poll()
            queue = list(self._pending_queue_uris)
            pos = self._pending_queue_idx
            opened_playlist = False
            if queue:
                try:
                    opened_playlist = self._ensure_kodi_playlist_matches(queue)
                except Exception:
                    opened_playlist = False
            if opened_playlist:
                self._rpc("Player.Open", {"item": {"playlistid": 1, "position": pos}}, timeout=18.0)
            else:
                self._rpc("Player.Open", {"item": {"file": to_open}}, timeout=18.0)
            return

        pid = self._active_player_id()
        if pid is not None:
            self._rpc("Player.PlayPause", {"playerid": pid, "play": True})
            self._invalidate_poll()
        elif self._last_opened_uri:
            self._opening_grace_until = time.time() + 5.0
            self._rpc("Player.Open", {"item": {"file": self._last_opened_uri}}, timeout=18.0)
            self._invalidate_poll()

    def pause(self) -> None:
        pid = self._active_player_id()
        if pid is not None:
            self._rpc("Player.PlayPause", {"playerid": pid, "play": False})
            self._invalidate_poll()

    def stop(self) -> None:
        self._pending_uri = None
        self._opening_grace_until = 0.0
        self._invalidate_poll()
        try:
            pid = self._active_player_id()
            if pid is not None:
                self._rpc("Player.Stop", {"playerid": pid})
        except Exception:
            pass

    def seek(self, target_hms: str) -> None:
        pid = self._active_player_id()
        if pid is None:
            raise RuntimeError("No active Kodi player")
        sec = max(0, parse_hms(target_hms))
        h = sec // 3600
        m = (sec % 3600) // 60
        s = sec % 60
        self._rpc(
            "Player.Seek",
            {
                "playerid": pid,
                "value": {"time": {"hours": h, "minutes": m, "seconds": s, "milliseconds": 0}},
            },
            timeout=15.0,
        )
        self._invalidate_poll()

    def get_subtitle(self) -> bool | None:
        try:
            pid = self._active_player_id()
            if pid is None:
                return None
            props = self._rpc("Player.GetProperties", {"playerid": pid, "properties": ["subtitleenabled"]})
            if isinstance(props, dict) and "subtitleenabled" in props:
                return bool(props["subtitleenabled"])
        except Exception:
            pass
        return None

    def set_subtitle(self, enabled: bool) -> None:
        pid = self._active_player_id()
        if pid is None:
            raise RuntimeError("No active Kodi player")
        self._rpc("Player.SetSubtitle", {"playerid": pid, "subtitle": "on" if enabled else "off"})

    def get_volume(self) -> int:
        props = self._rpc("Application.GetProperties", {"properties": ["volume"]}) or {}
        return int(props.get("volume", 100))

    def set_volume(self, volume: int) -> None:
        self._rpc("Application.SetVolume", {"volume": max(0, min(100, int(volume)))})

    def get_mute(self) -> bool:
        props = self._rpc("Application.GetProperties", {"properties": ["muted"]}) or {}
        return bool(props.get("muted", False))

    def set_mute(self, muted: bool) -> None:
        self._rpc("Application.SetMute", {"mute": bool(muted)})

    def _refresh_poll_if_stale(self) -> None:
        now = time.time()
        if now - self._poll_cache_ts < 0.45:
            return
        pid = self._active_player_id()
        if pid is None:
            state = "TRANSITIONING" if now < self._opening_grace_until else "STOPPED"
            self._cached_transport = {"state": state, "status": "OK"}
            self._cached_position = {"rel_time": "00:00:00", "duration": "00:00:00", "uri": ""}
            self._poll_cache_ts = now
            return

        batch = self._rpc_batch(
            [
                ("Player.GetProperties", {"playerid": pid, "properties": ["speed", "time", "totaltime"]}),
                ("Player.GetItem", {"playerid": pid, "properties": ["file"]}),
            ]
        )
        props = (batch[0].get("result") or {}) if len(batch) > 0 and isinstance(batch[0], dict) else {}
        item = ((batch[1].get("result") or {}).get("item") or {}) if len(batch) > 1 and isinstance(batch[1], dict) else {}

        speed = int(props.get("speed", 1) or 0)
        state = "PAUSED_PLAYBACK" if speed == 0 else "PLAYING"
        if state == "PLAYING":
            self._opening_grace_until = 0.0

        def _fmt(t: dict | None) -> str:
            if not isinstance(t, dict):
                return "00:00:00"
            sec = int(t.get("hours", 0)) * 3600 + int(t.get("minutes", 0)) * 60 + int(t.get("seconds", 0))
            return format_hms(sec)

        self._cached_transport = {"state": state, "status": "OK"}
        self._cached_position = {
            "rel_time": _fmt(props.get("time")),
            "duration": _fmt(props.get("totaltime")),
            "uri": str(item.get("file") or ""),
        }
        self._poll_cache_ts = time.time()

    def get_transport_info(self) -> dict[str, str]:
        self._refresh_poll_if_stale()
        return self._cached_transport

    def get_position_info(self) -> dict[str, str]:
        self._refresh_poll_if_stale()
        return self._cached_position

    # ---------------- Kodi Audio/Subtitle Track & Remote Helpers ----------------

    def get_tracks(self) -> dict | None:
        pid = self._active_player_id()
        if pid is None:
            return None
        props = self._rpc(
            "Player.GetProperties",
            {
                "playerid": pid,
                "properties": [
                    "audiostreams",
                    "currentaudiostream",
                    "subtitles",
                    "currentsubtitle",
                    "subtitleenabled",
                ],
            },
        )
        if not isinstance(props, dict):
            return None
        return {
            "audio_tracks": list(props.get("audiostreams") or []),
            "active_audio_idx": (props.get("currentaudiostream") or {}).get("index", -1),
            "subtitle_tracks": list(props.get("subtitles") or []),
            "active_sub_idx": (props.get("currentsubtitle") or {}).get("index", -1),
            "subtitle_enabled": bool(props.get("subtitleenabled", False)),
        }

    def set_audio_stream(self, index: int) -> None:
        pid = self._active_player_id()
        if pid is None:
            raise RuntimeError("No active Kodi player")
        self._rpc("Player.SetAudioStream", {"playerid": pid, "stream": int(index)})

    def set_subtitle_track(self, index: int) -> None:
        pid = self._active_player_id()
        if pid is None:
            raise RuntimeError("No active Kodi player")
        self._rpc("Player.SetSubtitle", {"playerid": pid, "subtitle": int(index), "enable": True})

    def send_input(self, action: str) -> None:
        mapping = {
            "UP": "Input.Up",
            "DOWN": "Input.Down",
            "LEFT": "Input.Left",
            "RIGHT": "Input.Right",
            "ENTER": "Input.Select",
            "OK": "Input.Select",
            "BACK": "Input.Back",
            "INFO": "Input.Info",
            "MENU": "Input.ShowOSD",
            "OSD": "Input.ShowOSD",
            "CONTEXT": "Input.ContextMenu",
            "HOME": "Input.Home",
        }
        method = mapping.get(action.upper())
        if method:
            self._rpc(method)
