"""LG webOS SSAP WebSocket + Pointer Input Socket remote control client."""

from __future__ import annotations

import asyncio
import json
import re
import ssl
import threading
import urllib.error
import urllib.request

import aiohttp


def extract_dev_session_token(raw: str) -> str | None:
    """Extract and validate an alphanumeric LG Developer Mode session token."""
    trimmed = (raw or "").strip()
    if not trimmed:
        return None
    m = re.search(r"(?:sessionToken|SESSION_TOKEN)[=:]\s*['\"]?([0-9a-zA-Z]+)", trimmed)
    if m:
        return m.group(1)
    return trimmed if re.fullmatch(r"[0-9a-zA-Z]+", trimmed) else None


def check_dev_mode_session(token: str, timeout: float = 6.0) -> str | None:
    """Query LG server for remaining Developer Mode session time (e.g. '999:59:24')."""
    tok = extract_dev_session_token(token)
    if not tok:
        return None
    url = f"https://developer.lge.com/secure/CheckDevModeSession.dev?sessionToken={tok}"
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"}, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            obj = json.loads(resp.read().decode("utf-8", "replace").strip())
            if isinstance(obj, dict) and str(obj.get("result") or "").lower() == "success":
                rem = str(obj.get("errorMsg") or "").strip()
                return rem or None
    except Exception:
        pass
    return None


def renew_dev_mode_session(token: str, timeout: float = 8.0) -> tuple[bool, str]:
    """Call LG Developer Mode renewal API and verify JSON result == 'success'."""
    tok = extract_dev_session_token(token)
    if not tok:
        return False, "Invalid or empty LG Developer Mode session token (alphanumeric only)."
    url = f"https://developer.lge.com/secure/ResetDevModeSession.dev?sessionToken={tok}"
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"}, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8", "replace").strip()
            obj = json.loads(body)
            if isinstance(obj, dict) and str(obj.get("result") or "").lower() == "success":
                rem = check_dev_mode_session(tok, timeout=timeout)
                if rem:
                    return True, f"LG Dev Mode renewed • Server timer: {rem}"
                return True, "LG Dev Mode session renewed"
            err = (obj.get("errorMsg") or obj.get("message") or body[:120]) if isinstance(obj, dict) else body[:120]
            return False, f"LG server rejected renewal: {err}"
    except urllib.error.HTTPError as exc:
        return False, f"Renewal HTTP {exc.code}"
    except Exception as exc:
        return False, f"Renewal failed: {exc}"


class WebOsSsapClient:
    """Lightweight LG webOS SSAP WebSocket + Pointer Input client using aiohttp."""

    _PERMISSIONS = [
        "LAUNCH",
        "LAUNCH_WEBAPP",
        "APP_TO_APP",
        "CLOSE",
        "TEST_OPEN",
        "TEST_PROTECTED",
        "CONTROL_AUDIO",
        "CONTROL_DISPLAY",
        "CONTROL_INPUT_JOYSTICK",
        "CONTROL_INPUT_MEDIA_RECORDING",
        "CONTROL_INPUT_MEDIA_PLAYBACK",
        "CONTROL_INPUT_TV",
        "CONTROL_POWER",
        "READ_APP_STATUS",
        "READ_CURRENT_CHANNEL",
        "READ_INPUT_DEVICE_LIST",
        "READ_NETWORK_STATE",
        "READ_RUNNING_APPS",
        "READ_TV_CHANNEL_LIST",
        "READ_COUNTRY_INFO",
        "READ_SETTINGS",
        "CONTROL_MOUSE_AND_KEYBOARD",
        "READ_INSTALLED_APPS",
    ]

    def __init__(self, get_key, set_key, on_status, on_log=None) -> None:
        self._get_key = get_key
        self._set_key = set_key
        self._on_status = on_status
        self._on_log = on_log or (lambda _m: None)
        self.state = "DISCONNECTED"
        self.tv_ip: str | None = None
        self._loop: asyncio.AbstractEventLoop | None = None
        self._thread: threading.Thread | None = None
        self._ws = None
        self._pws = None
        self._pending: dict[str, asyncio.Future] = {}
        self._req_id = 0
        self._stop_req = False

    def _emit_status(self, st: str, msg: str) -> None:
        self.state = st
        try:
            self._on_status(st, msg)
        except Exception:
            pass

    def connect(self, tv_ip: str, force_repair: bool = False) -> None:
        ip = tv_ip.strip()
        if not ip:
            return
        if force_repair:
            self._set_key(ip, None)
        self.disconnect()
        self.tv_ip = ip
        self._stop_req = False
        self._emit_status("CONNECTING", f"Connecting to TV ({ip})...")
        self._thread = threading.Thread(target=self._run_thread, args=(ip,), daemon=True)
        self._thread.start()

    def _run_thread(self, ip: str) -> None:
        loop = asyncio.new_event_loop()
        self._loop = loop
        try:
            loop.run_until_complete(self._async_main(ip))
        except Exception as exc:
            if not self._stop_req:
                self._emit_status("ERROR", f"SSAP error: {exc}")
        finally:
            self._ws = None
            self._pws = None
            self._loop = None
            try:
                loop.close()
            except Exception:
                pass

    async def _async_main(self, ip: str) -> None:
        ssl_ctx = ssl.create_default_context()
        ssl_ctx.check_hostname = False
        ssl_ctx.verify_mode = ssl.CERT_NONE
        timeout = aiohttp.ClientTimeout(total=None, connect=4.0)

        async with aiohttp.ClientSession(timeout=timeout) as sess:
            ws = None
            last_err = None
            for url, ssl_arg in ((f"wss://{ip}:3001", ssl_ctx), (f"ws://{ip}:3000", None)):
                try:
                    ws = await sess.ws_connect(url, ssl=ssl_arg, heartbeat=20.0)
                    break
                except Exception as exc:
                    last_err = exc
            if ws is None:
                self._emit_status(
                    "ERROR",
                    f"SSAP unreachable ({last_err or 'Enable LG Connect Apps in TV Settings'})",
                )
                return

            self._ws = ws
            await self._send_register(ws, ip)

            async for msg in ws:
                if self._stop_req:
                    break
                if msg.type != aiohttp.WSMsgType.TEXT:
                    continue
                try:
                    obj = json.loads(msg.data)
                except Exception:
                    continue
                mtype = obj.get("type")
                mid = obj.get("id")
                payload = obj.get("payload") or {}

                if mtype == "response":
                    if isinstance(mid, str) and mid.startswith("reg_"):
                        if payload.get("pairingType") == "PROMPT":
                            self._emit_status("AWAITING_TV_PROMPT", "Accept pairing prompt on TV screen...")
                            self._on_log("LG TV pairing prompt shown — click Accept on TV")
                    elif mid in self._pending:
                        fut = self._pending.pop(mid)
                        if not fut.done():
                            fut.set_result(obj)
                elif mtype == "registered":
                    key = payload.get("client-key")
                    if key:
                        self._set_key(ip, key)
                    self._emit_status("PAIRED", "TV Remote paired & ready")
                    self._on_log(f"LG TV Remote paired ({ip})")
                    asyncio.create_task(self._open_pointer_socket(sess, ssl_ctx))
                elif mtype == "error":
                    if mid in self._pending:
                        fut = self._pending.pop(mid)
                        if not fut.done():
                            fut.set_result(obj)
                    elif isinstance(mid, str) and mid.startswith("reg_"):
                        self._set_key(ip, None)
                        self._emit_status("ERROR", f"Pairing error: {obj.get('error', 'Declined')}")

            if not self._stop_req and self.state == "PAIRED":
                self._emit_status("DISCONNECTED", "TV Remote disconnected")

    async def _send_register(self, ws, ip: str) -> None:
        self._req_id += 1
        saved = self._get_key(ip)
        payload: dict = {
            "pairingType": "PROMPT",
            "manifest": {
                "manifestVersion": 1,
                "appVersion": "1.0.0",
                "permissions": self._PERMISSIONS,
                "signatures": [
                    {
                        "signatureVersion": 1,
                        "signature": "eyJhbGdvcml0aG0iOiJSU0EtU0hBMjU2Iiwia2V5SWQiOiJ0ZXN0LXNpZ25pbmctY2VydCIsInNpZ25hdHVyZVZlcnNpb24iOjF9",
                    }
                ],
            },
        }
        if saved:
            payload["client-key"] = saved
        else:
            payload["forcePairing"] = False
        await ws.send_str(json.dumps({"type": "register", "id": f"reg_{self._req_id}", "payload": payload}))

    async def _request(self, uri: str, payload: dict | None = None, timeout: float = 4.5) -> dict | None:
        if self._ws is None or self._loop is None:
            return None
        self._req_id += 1
        rid = f"req_{self._req_id}"
        fut = self._loop.create_future()
        self._pending[rid] = fut
        body = {"type": "request", "id": rid, "uri": uri, "payload": payload or {}}
        await self._ws.send_str(json.dumps(body))
        try:
            return await asyncio.wait_for(fut, timeout=timeout)
        except Exception:
            self._pending.pop(rid, None)
            return None

    async def _open_pointer_socket(self, sess: aiohttp.ClientSession, ssl_ctx: ssl.SSLContext) -> None:
        resp = await self._request("ssap://com.webos.service.networkinput/getPointerInputSocket")
        sock_path = ((resp or {}).get("payload") or {}).get("socketPath")
        if not sock_path:
            return
        try:
            ssl_arg = ssl_ctx if sock_path.startswith("wss://") else None
            self._pws = await sess.ws_connect(sock_path, ssl=ssl_arg, heartbeat=20.0)
        except Exception:
            self._pws = None

    def send_button(self, name: str) -> bool:
        if self.state != "PAIRED" or self._loop is None:
            return False

        async def _send() -> None:
            if self._pws is None or self._pws.closed:
                return
            await self._pws.send_str(f"type:button\nname:{name.upper()}\n\n")

        asyncio.run_coroutine_threadsafe(_send(), self._loop)
        return True

    def set_system_caption_size(self, size: str, cb) -> None:
        if self.state != "PAIRED" or self._loop is None:
            cb(False, "Pair TV Remote first")
            return

        async def _go() -> None:
            resp = await self._request(
                "ssap://settings/setSystemSettings",
                {
                    "category": "caption",
                    "settings": {"captionEnable": "on", "captionStyle": "manual", "captionSize": size},
                },
            )
            ok = bool(resp and resp.get("type") == "response" and (resp.get("payload") or {}).get("returnValue"))
            if ok:
                cb(True, f"TV caption size set to {size}")
            else:
                err = (resp or {}).get("error") or "TV blocked remote system caption writes; use TV SUB Menu below"
                cb(False, err)

        asyncio.run_coroutine_threadsafe(_go(), self._loop)

    def get_foreground_app_id(self, cb) -> None:
        if self.state != "PAIRED" or self._loop is None:
            cb(None)
            return

        async def _go() -> None:
            resp = await self._request("ssap://com.webos.applicationManager/getForegroundAppInfo")
            cb(((resp or {}).get("payload") or {}).get("appId"))

        asyncio.run_coroutine_threadsafe(_go(), self._loop)

    def launch_app(self, app_id: str, params: dict | None = None, cb=None) -> None:
        if self.state != "PAIRED" or self._loop is None:
            if cb:
                cb(False, "Pair TV Remote first")
            return

        async def _go() -> None:
            payload: dict = {"id": app_id}
            if params:
                payload["params"] = params
            resp = await self._request("ssap://system.launcher/launch", payload)
            ok = bool(resp and resp.get("type") == "response" and (resp.get("payload") or {}).get("returnValue"))
            msg = f"Launched {app_id} on TV" if ok else ((resp or {}).get("error") or f"Failed to launch {app_id} on TV")
            if cb:
                cb(ok, msg)

        asyncio.run_coroutine_threadsafe(_go(), self._loop)

    def launch_app_matching(self, keyword: str, fallback_id: str, cb=None) -> None:
        if self.state != "PAIRED" or self._loop is None:
            if cb:
                cb(False, "Pair TV Remote first")
            return

        async def _go() -> None:
            target_id = fallback_id
            lp = await self._request("ssap://com.webos.applicationManager/listLaunchPoints")
            points = ((lp or {}).get("payload") or {}).get("launchPoints") or []
            for item in points:
                if not isinstance(item, dict):
                    continue
                aid = str(item.get("id") or "")
                title = str(item.get("title") or "")
                if keyword.lower() in aid.lower() or keyword.lower() in title.lower():
                    if aid:
                        target_id = aid
                        break

            resp = await self._request("ssap://system.launcher/launch", {"id": target_id})
            ok = bool(resp and resp.get("type") == "response" and (resp.get("payload") or {}).get("returnValue"))
            if ok:
                msg = f"Launched {target_id} on TV"
            else:
                msg = (resp or {}).get("error") or f"Failed to launch {target_id} on TV"
            if cb:
                cb(ok, msg)

        asyncio.run_coroutine_threadsafe(_go(), self._loop)

    def disconnect(self) -> None:
        self._stop_req = True
        loop = self._loop
        if loop and not loop.is_closed():
            async def _close() -> None:
                for s in (self._pws, self._ws):
                    if s is not None:
                        try:
                            await s.close()
                        except Exception:
                            pass

            try:
                asyncio.run_coroutine_threadsafe(_close(), loop)
            except Exception:
                pass
        self._emit_status("DISCONNECTED", "Disconnected")
