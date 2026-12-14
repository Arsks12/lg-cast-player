"""Playlist playback controller with TV state monitoring, seek coalescing, and auto-resume."""

from __future__ import annotations

import re
import threading
import time

from .dlna import DLNAClient
from .models import Episode, format_hms, named_proxy_url, parse_hms
from .proxy import UpstreamMetaCache, probe_url_sync


class PlaylistController:
    """Drives sequential episode playback, seek coalescing, resume seeking, and auto-next."""

    def __init__(
        self,
        episodes: list[Episode],
        dlna: DLNAClient,
        base_url: str,
        meta_cache: UpstreamMetaCache,
        autoplay: bool = True,
        on_state=None,
        pl_id: int = 1,
        on_progress=None,
    ) -> None:
        self.episodes = list(episodes)
        self.dlna = dlna
        self.base_url = base_url
        self.meta_cache = meta_cache
        self.autoplay = autoplay
        self.on_state = on_state
        self.on_progress = on_progress
        self.pl_id = pl_id
        self.current_idx: int = 0
        self._lock = threading.Lock()
        self._stop_event = threading.Event()
        self._manual_stop = False
        self._has_played = False
        self._last_rel_sec = 0
        self._last_dur_sec = 0
        self._pending_resume_sec = 0
        self._seek_hold_target: int | None = None
        self._seek_hold_dispatched = False
        self._seek_hold_dispatched_at = 0.0
        self._seek_hold_deadline = 0.0
        self._seek_last_tv_rel = -1
        self._seek_saw_jump = False
        self._last_state_name = "PLAYING"
        self._seek_timer: threading.Timer | None = None
        self._seek_soap_lock = threading.Lock()

    def set_initial_index(self, idx: int) -> None:
        with self._lock:
            if self.episodes:
                self.current_idx = max(0, min(int(idx), len(self.episodes) - 1))
            else:
                self.current_idx = max(0, int(idx))

    def update_episodes(self, episodes: list[Episode], pl_id: int | None = None) -> None:
        with self._lock:
            self.episodes = list(episodes)
            if pl_id is not None:
                self.pl_id = pl_id
            if self.current_idx >= len(self.episodes):
                self.current_idx = max(0, len(self.episodes) - 1)
            uris = [self.named_proxy_url(ep) for ep in self.episodes]
        sync_fn = getattr(self.dlna, "sync_playlist_queue", None)
        if callable(sync_fn):
            threading.Thread(target=lambda: sync_fn(uris), daemon=True).start()

    def proxy_url(self, ep: Episode) -> str:
        return f"{self.base_url}/pl/{self.pl_id}/ep/{ep.index}{ep.ext}"

    def named_proxy_url(self, ep: Episode) -> str:
        return named_proxy_url(self.base_url, ep, self.pl_id)

    def _get_size_sync(self, ep: Episode) -> int | None:
        cached = self.meta_cache.get_cached(ep.url)
        if cached is not None:
            return cached.size
        try:
            info = probe_url_sync(ep.url)
            self.meta_cache.set_cached(ep.url, info)
            return info.size
        except Exception:
            return None

    def _queue_next_async(self, next_one_based: int) -> None:
        if not self.autoplay or next_one_based > len(self.episodes):
            return
        ep = self.episodes[next_one_based - 1]
        uri = self.named_proxy_url(ep)

        def _worker() -> None:
            try:
                size = self._get_size_sync(ep)
                self.dlna.set_next_av_transport_uri(uri, ep.title, ep.mime_type, size=size)
            except Exception:
                pass

        threading.Thread(target=_worker, daemon=True).start()

    def play_episode(self, one_based_index: int, resume_sec: int = 0) -> None:
        if one_based_index < 1 or one_based_index > len(self.episodes):
            print(f"Episode index out of range (1..{len(self.episodes)}).")
            return

        ep = self.episodes[one_based_index - 1]
        uri = self.named_proxy_url(ep)
        queue_uris = [self.named_proxy_url(it) for it in self.episodes]
        size = self._get_size_sync(ep)
        target_resume = max(0, int(resume_sec))

        with self._lock:
            self.current_idx = one_based_index - 1
            self._manual_stop = True
            self._has_played = False
            self._pending_resume_sec = target_resume
            self._seek_hold_target = None
            if self._seek_timer is not None:
                self._seek_timer.cancel()
                self._seek_timer = None
            self._last_rel_sec = target_resume
            self._last_dur_sec = 0

            q_fn = getattr(self.dlna, "set_playlist_queue", None)
            if callable(q_fn):
                q_fn(queue_uris, one_based_index - 1)
            stop_check = getattr(self.dlna, "should_stop_before_play", None)
            should_stop = bool(stop_check()) if callable(stop_check) else True
            if should_stop:
                try:
                    self.dlna.stop()
                except Exception:
                    pass
                time.sleep(0.3)

            try:
                try:
                    self.dlna.set_av_transport_uri(uri, ep.title, ep.mime_type, size=size)
                except Exception as exc:
                    if not should_stop or not self._is_transient_dlna_error(exc):
                        raise
                    time.sleep(0.65)
                    self.dlna.set_av_transport_uri(uri, ep.title, ep.mime_type, size=size)
                is_dlna_mode = not callable(getattr(self.dlna, "set_playlist_queue", None))
                self._play_with_retry(initial_wait=0.35 if is_dlna_mode else 0.0)
                self._manual_stop = False
            except Exception:
                self._manual_stop = False
                self._pending_resume_sec = 0
                raise

        self._queue_next_async(one_based_index + 1)
        size_mb = f" ({size / (1024 * 1024):.1f} MB)" if size else ""
        print(f"\n[Playing {ep.index}/{len(self.episodes)}] {ep.title}{size_mb}")
        if target_resume >= 10:
            threading.Thread(
                target=self._apply_pending_resume_seek,
                args=(one_based_index - 1, target_resume),
                daemon=True,
            ).start()

    def _apply_pending_resume_seek(self, expected_idx: int, target_sec: int) -> None:
        hms = format_hms(target_sec)
        for attempt in range(24):
            if self._stop_event.is_set():
                return
            time.sleep(0.5)
            with self._lock:
                if self.current_idx != expected_idx or self._pending_resume_sec != target_sec:
                    return
            try:
                st = self.dlna.get_transport_info().get("state", "")
            except Exception:
                continue
            if st == "PLAYING":
                for _ in range(3):
                    with self._lock:
                        if self.current_idx != expected_idx or self._pending_resume_sec != target_sec:
                            return
                    try:
                        self.dlna.seek(hms)
                        with self._lock:
                            if self._pending_resume_sec == target_sec:
                                self._pending_resume_sec = 0
                                self._last_rel_sec = target_sec
                        print(f"[Resumed at {hms}]")
                        return
                    except Exception:
                        time.sleep(1.0)
                with self._lock:
                    self._pending_resume_sec = 0
                return
            elif st in ("STOPPED", "NO_MEDIA_PRESENT") and attempt > 6:
                with self._lock:
                    self._pending_resume_sec = 0
                return
        with self._lock:
            self._pending_resume_sec = 0

    def next_episode(self) -> bool:
        nxt = self.current_idx + 2
        if nxt > len(self.episodes):
            print("Reached end of playlist.")
            return False
        self.play_episode(nxt)
        return True

    def prev_episode(self) -> None:
        prv = self.current_idx
        if prv < 1:
            print("Already at the first episode.")
            return
        self.play_episode(prv)

    @staticmethod
    def _is_transient_dlna_error(exc: Exception) -> bool:
        msg = str(exc)
        return any(tok in msg for tok in ("501", "701", "402", "Action Failed", "Transition not available", "timed out"))

    def _play_with_retry(self, initial_wait: float = 0.0) -> None:
        is_dlna_mode = not callable(getattr(self.dlna, "set_playlist_queue", None))
        if not is_dlna_mode:
            self.dlna.play()
            return
        if initial_wait > 0:
            time.sleep(initial_wait)
        last_exc: Exception | None = None
        for attempt in range(6):
            try:
                if self.dlna.get_transport_info().get("state") == "PLAYING":
                    return
            except Exception:
                pass
            try:
                self.dlna.play()
                return
            except Exception as exc:
                last_exc = exc
                try:
                    if self.dlna.get_transport_info().get("state") == "PLAYING":
                        return
                except Exception:
                    pass
                if not self._is_transient_dlna_error(exc) or attempt == 5:
                    raise
                time.sleep(0.65 if attempt < 2 else 0.9)
        if last_exc is not None:
            raise last_exc

    def pause(self) -> None:
        self.dlna.pause()
        print("Paused.")

    def resume(self) -> None:
        self._play_with_retry(initial_wait=0.0)
        print("Resumed.")

    def stop(self) -> None:
        with self._lock:
            self._manual_stop = True
        self.dlna.stop()
        print("Stopped.")

    def effective_rel_sec(self, fallback_sec: int) -> int:
        return self._seek_hold_target if self._seek_hold_target is not None else fallback_sec

    def skip_by_delta(self, delta_sec: int, fallback_rel: int, fallback_dur: int, on_log=None) -> None:
        with self._lock:
            dur = self._last_dur_sec if self._last_dur_sec > 0 else fallback_dur
            if dur > 0 and self._last_dur_sec == 0:
                self._last_dur_sec = dur
            base = self._seek_hold_target if self._seek_hold_target is not None else (
                self._last_rel_sec if self._last_rel_sec > 0 else fallback_rel
            )
            max_s = max(0, dur - 2) if dur > 0 else 10**9
            target = max(0, min(int(base + delta_sec), max_s))
        self.request_seek(target, debounce_s=0.45, on_log=on_log)

    def request_seek(self, target_sec: int, debounce_s: float = 0.45, on_log=None) -> None:
        with self._lock:
            max_s = max(0, self._last_dur_sec - 2) if self._last_dur_sec > 0 else 10**9
            clamped = max(0, min(int(target_sec), max_s))
            self._seek_hold_target = clamped
            self._seek_hold_dispatched = False
            self._seek_hold_dispatched_at = 0.0
            self._seek_hold_deadline = time.time() + 18.0
            self._seek_last_tv_rel = -1
            self._seek_saw_jump = False
            self._last_rel_sec = clamped
            if self._seek_timer is not None:
                self._seek_timer.cancel()
            dur = self._last_dur_sec
            snap = {
                "state": self._last_state_name,
                "status": "OK",
                "rel_sec": clamped,
                "dur_sec": dur,
                "rel_time": format_hms(clamped),
                "duration": format_hms(dur),
                "current_idx": self.current_idx,
                "pl_id": self.pl_id,
                "is_buffering": True,
            }

        if self.on_state is not None:
            try:
                self.on_state(snap)
            except Exception:
                pass

        def _dispatch() -> None:
            with self._seek_soap_lock:
                hms = format_hms(clamped)
                with self._lock:
                    if self._seek_hold_target != clamped:
                        return
                    self._seek_hold_dispatched = True
                    now_ts = time.time()
                    self._seek_hold_dispatched_at = now_ts
                    self._seek_hold_deadline = now_ts + 15.0
                try:
                    self.dlna.seek(hms)
                    if on_log:
                        on_log(f"Seeked to {hms}")
                except Exception as exc:
                    with self._lock:
                        if self._seek_hold_target == clamped:
                            self._seek_hold_target = None
                    if on_log:
                        on_log(f"Seek error: {exc}")

        timer = threading.Timer(max(0.04, debounce_s), _dispatch)
        timer.daemon = True
        with self._lock:
            self._seek_timer = timer
        timer.start()

    def seek(self, target_hms: str) -> None:
        self.dlna.seek(target_hms)
        print(f"Seeked to {target_hms}.")

    def set_subtitle(self, enabled: bool) -> None:
        self.dlna.set_subtitle(enabled)
        print(f"Subtitles {'ON' if enabled else 'OFF'}.")

    def print_status(self) -> None:
        ep = self.episodes[self.current_idx]
        tinfo = self.dlna.get_transport_info()
        pinfo = self.dlna.get_position_info()
        print(
            f"[{ep.index}/{len(self.episodes)}] {ep.title}\n"
            f"  State: {tinfo['state']} ({tinfo['status']}) | "
            f"Time: {pinfo['rel_time']} / {pinfo['duration']}"
        )

    def start_monitor(self) -> threading.Thread:
        t = threading.Thread(target=self._monitor_loop, daemon=True)
        t.start()
        return t

    def shutdown(self) -> None:
        self._stop_event.set()
        with self._lock:
            if self._seek_timer is not None:
                self._seek_timer.cancel()
                self._seek_timer = None

    def _monitor_loop(self) -> None:
        while not self._stop_event.wait(1.5):
            if not self.autoplay and self.on_state is None:
                continue
            try:
                tinfo = self.dlna.get_transport_info()
                state = tinfo["state"]
                pinfo = self.dlna.get_position_info()
            except Exception:
                continue

            rel_sec = parse_hms(pinfo["rel_time"])
            dur_sec = parse_hms(pinfo["duration"])
            uri_m = re.search(r"(?:/pl/(\d+))?/ep/(\d+)(?=[/.]|$)", pinfo["uri"])

            should_advance = False
            synced_idx: int | None = None
            prev_finished_ep: Episode | None = None
            prev_finished_dur = 0
            active_ep: Episode | None = None
            prog_rel = 0
            prog_dur = 0

            with self._lock:
                self._last_state_name = state
                uri_pl = int(uri_m.group(1)) if (uri_m and uri_m.group(1)) else self.pl_id
                if uri_m and uri_pl == self.pl_id and state in (
                    "PLAYING",
                    "LG_TRANSITIONING",
                    "TRANSITIONING",
                    "PAUSED_PLAYBACK",
                    "PAUSED",
                ):
                    tv_one_based = int(uri_m.group(2))
                    if 1 <= tv_one_based <= len(self.episodes) and tv_one_based - 1 != self.current_idx:
                        if self._last_dur_sec > 0 and self._last_rel_sec >= max(0, self._last_dur_sec - 35):
                            prev_finished_ep = self.episodes[self.current_idx]
                            prev_finished_dur = self._last_dur_sec
                        self.current_idx = tv_one_based - 1
                        self._has_played = True
                        self._pending_resume_sec = 0
                        self._seek_hold_target = None
                        self._last_rel_sec = rel_sec if rel_sec > 0 else 0
                        self._last_dur_sec = dur_sec if dur_sec > 0 else 0
                        synced_idx = tv_one_based

                hold_t = self._seek_hold_target
                if hold_t is not None:
                    now_ts = time.time()
                    timed_out = now_ts > self._seek_hold_deadline
                    stopped = self._seek_hold_dispatched and state in ("STOPPED", "NO_MEDIA_PRESENT")
                    if state in ("TRANSITIONING", "LG_TRANSITIONING", "BUFFERING") or rel_sec == 0:
                        self._seek_saw_jump = True
                    elif self._seek_last_tv_rel > 0 and abs(rel_sec - self._seek_last_tv_rel) >= 8:
                        self._seek_saw_jump = True
                    past_settle = self._seek_hold_dispatched and (now_ts - self._seek_hold_dispatched_at >= 1.2)
                    landed_exact = past_settle and state == "PLAYING" and rel_sec > 0 and abs(rel_sec - hold_t) <= 8
                    landed_after_jump = past_settle and state == "PLAYING" and self._seek_saw_jump and rel_sec > 0
                    if timed_out or stopped or landed_exact or landed_after_jump:
                        self._seek_hold_target = None
                        self._seek_last_tv_rel = -1
                        self._seek_saw_jump = False
                    else:
                        self._seek_last_tv_rel = rel_sec

                if state in ("PLAYING", "LG_TRANSITIONING", "PAUSED_PLAYBACK", "PAUSED") or (
                    state == "TRANSITIONING" and rel_sec > 0
                ):
                    if state in ("PLAYING", "LG_TRANSITIONING"):
                        self._has_played = True
                    if dur_sec > 0:
                        self._last_dur_sec = dur_sec
                    if self._seek_hold_target is None:
                        if self._pending_resume_sec <= 0 and rel_sec > 0:
                            self._last_rel_sec = rel_sec
                        if self._pending_resume_sec <= 0 and self._last_rel_sec > 0 and 0 <= self.current_idx < len(self.episodes):
                            active_ep = self.episodes[self.current_idx]
                            prog_rel = self._last_rel_sec
                            prog_dur = self._last_dur_sec
                elif state in ("STOPPED", "NO_MEDIA_PRESENT") and self._has_played and self._seek_hold_target is None:
                    near_end = self._last_dur_sec > 0 and self._last_rel_sec >= max(0, self._last_dur_sec - 25)
                    if near_end:
                        if 0 <= self.current_idx < len(self.episodes):
                            prev_finished_ep = self.episodes[self.current_idx]
                            prev_finished_dur = self._last_dur_sec
                        self._has_played = False
                        if self.autoplay and not self._manual_stop:
                            should_advance = True

                cur_idx_snapshot = self.current_idx
                cur_pl_snapshot = self.pl_id
                last_rel_snap = self._last_rel_sec
                last_dur_snap = self._last_dur_sec
                pending_res_snap = self._pending_resume_sec
                active_hold_snap = self._seek_hold_target

            is_transient_zero = (
                (state in ("TRANSITIONING", "LG_TRANSITIONING", "PAUSED_PLAYBACK", "PAUSED") and rel_sec == 0 and last_rel_snap > 0)
                or (pending_res_snap > 0 and last_rel_snap > 0)
            )
            eff_rel = active_hold_snap if active_hold_snap is not None else (last_rel_snap if is_transient_zero else rel_sec)
            eff_dur = last_dur_snap if (dur_sec == 0 and last_dur_snap > 0 and state not in ("STOPPED", "NO_MEDIA_PRESENT")) else dur_sec
            eff_rel_str = format_hms(eff_rel) if (active_hold_snap is not None or is_transient_zero) else pinfo["rel_time"]
            eff_dur_str = format_hms(eff_dur) if eff_dur != dur_sec else pinfo["duration"]
            eff_buffering = (
                (active_hold_snap is not None)
                or (pending_res_snap > 0)
                or (state in ("TRANSITIONING", "LG_TRANSITIONING", "BUFFERING"))
            )

            if self.on_progress is not None:
                try:
                    if prev_finished_ep is not None:
                        self.on_progress(prev_finished_ep, 0, prev_finished_dur, True)
                    elif active_ep is not None and prog_rel > 5:
                        finished = prog_dur > 0 and prog_rel >= max(0, prog_dur - 25)
                        self.on_progress(active_ep, 0 if finished else prog_rel, prog_dur, finished)
                except Exception:
                    pass

            if self.on_state is not None:
                try:
                    self.on_state(
                        {
                            "state": state,
                            "status": tinfo["status"],
                            "rel_sec": eff_rel,
                            "dur_sec": eff_dur,
                            "rel_time": eff_rel_str,
                            "duration": eff_dur_str,
                            "current_idx": cur_idx_snapshot,
                            "pl_id": cur_pl_snapshot,
                            "is_buffering": eff_buffering,
                        }
                    )
                except Exception:
                    pass

            if synced_idx is not None:
                ep = self.episodes[synced_idx - 1]
                print(f"\n[TV switched to {ep.index}/{len(self.episodes)}] {ep.title}")
                self._queue_next_async(synced_idx + 1)
            elif should_advance:
                if not self.next_episode():
                    print("Playlist finished.")
