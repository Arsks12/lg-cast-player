"""Concurrent aiohttp HTTP-Range proxy, UPnP ContentDirectory / ConnectionManager & GENA event server."""

from __future__ import annotations

import asyncio
from pathlib import Path
import re
import sys
import threading
import urllib.parse
import uuid
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape as xml_escape

import aiohttp
from aiohttp import web

from .media_server import CDS_SCPD_XML, CMS_SCPD_XML, MediaServerConfig
from .models import (
    DLNA_FLAGS,
    MIME_BY_EXT,
    STREAM_WRITE_CHUNK,
    USER_AGENT,
    Episode,
    UpstreamInfo,
    detect_ext_and_mime,
    is_local_source,
    parse_range_header,
)


class UpstreamMetaCache:
    """Resolves redirects and caches size/range metadata keyed by source URL."""

    def __init__(self) -> None:
        self._info: dict[str, UpstreamInfo] = {}
        self._locks: dict[str, asyncio.Lock] = {}

    def get_cached(self, url: str) -> UpstreamInfo | None:
        return self._info.get(url)

    def set_cached(self, url: str, info: UpstreamInfo) -> None:
        self._info[url] = info

    def invalidate(self, url: str) -> None:
        self._info.pop(url, None)

    def clear(self) -> None:
        self._info.clear()

    async def resolve(self, session: aiohttp.ClientSession, ep: Episode) -> UpstreamInfo:
        local = is_local_source(ep.url)
        if local is not None:
            return UpstreamInfo(
                final_url=str(local),
                size=local.stat().st_size,
                accept_ranges=True,
                filename=local.name,
                content_type=ep.mime_type,
            )

        cached = self._info.get(ep.url)
        if cached is not None:
            return cached

        lock = self._locks.setdefault(ep.url, asyncio.Lock())
        async with lock:
            cached = self._info.get(ep.url)
            if cached is not None:
                return cached

            info = await self._probe(session, ep.url)
            self._info[ep.url] = info
            return info

    async def _probe(self, session: aiohttp.ClientSession, url: str) -> UpstreamInfo:
        filename: str | None = None
        content_type: str | None = None
        size: int | None = None
        accept_ranges = False
        final_url = url

        try:
            async with session.get(
                url,
                headers={"User-Agent": USER_AGENT, "Range": "bytes=0-0"},
                allow_redirects=True,
            ) as resp:
                final_url = str(resp.url)
                content_type = resp.headers.get("Content-Type")
                cd = resp.headers.get("Content-Disposition", "")
                m_fn = re.search(r'filename\*?=(?:UTF-8\'\')?"?([^";\r\n]+)"?', cd, re.I)
                if m_fn:
                    filename = urllib.parse.unquote(m_fn.group(1).strip())
                cr = resp.headers.get("Content-Range", "")
                m_sz = re.search(r"/(\d+)$", cr)
                if m_sz:
                    size = int(m_sz.group(1))
                    accept_ranges = True
                elif resp.status == 200:
                    cl = resp.headers.get("Content-Length", "")
                    if cl.isdigit():
                        size = int(cl)
                    accept_ranges = resp.headers.get("Accept-Ranges", "").lower() == "bytes"
                await resp.read()
        except Exception:
            pass

        if size is None:
            try:
                async with session.head(url, headers={"User-Agent": USER_AGENT}, allow_redirects=True) as resp:
                    final_url = str(resp.url)
                    content_type = content_type or resp.headers.get("Content-Type")
                    cl = resp.headers.get("Content-Length", "")
                    if cl.isdigit():
                        size = int(cl)
                    if resp.headers.get("Accept-Ranges", "").lower() == "bytes":
                        accept_ranges = True
            except Exception:
                pass

        return UpstreamInfo(
            final_url=final_url,
            size=size,
            accept_ranges=accept_ranges,
            filename=filename,
            content_type=content_type,
        )


def probe_url_sync(url: str) -> UpstreamInfo:
    """Synchronous one-shot probe for a direct URL or local file."""
    local = is_local_source(url)
    if local is not None:
        _ext, mime = detect_ext_and_mime(str(local))
        return UpstreamInfo(
            final_url=str(local),
            size=local.stat().st_size,
            accept_ranges=True,
            filename=local.name,
            content_type=mime,
        )

    async def _run() -> UpstreamInfo:
        timeout = aiohttp.ClientTimeout(total=20, sock_connect=10, sock_read=15)
        async with aiohttp.ClientSession(timeout=timeout) as session:
            return await UpstreamMetaCache()._probe(session, url)

    return asyncio.run(_run())


def build_single_url_episode(url: str, title_override: str | None = None) -> tuple[Episode, UpstreamInfo]:
    """Probe a single URL or local file and build an Episode descriptor."""
    info = probe_url_sync(url)
    ext, mime = detect_ext_and_mime(url, filename=info.filename, content_type=info.content_type)
    title = title_override or (Path(info.filename).stem if info.filename else "Direct Stream")
    return Episode(index=1, title=title, url=url, ext=ext, mime_type=mime), info


def soap_ok(service: str, action: str, inner_xml: str) -> bytes:
    """Build a standard UPnP SOAP response envelope."""
    return (
        '<?xml version="1.0" encoding="utf-8"?>'
        '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
        's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">'
        "<s:Body>"
        f'<u:{action}Response xmlns:u="{service}">{inner_xml}</u:{action}Response>'
        "</s:Body>"
        "</s:Envelope>"
    ).encode("utf-8")


class ConcurrentProxyApp:
    """aiohttp.web server providing DLNA MediaServer + concurrent range streaming."""

    def __init__(
        self,
        dms: MediaServerConfig,
        connections: int = 6,
        chunk_bytes: int = 2 * 1024 * 1024,
    ) -> None:
        self.dms = dms
        self.connections = max(1, connections)
        self.chunk_bytes = max(256 * 1024, chunk_bytes)
        self.prefetch_chunks = max(self.connections + 2, 8)
        self._session: aiohttp.ClientSession | None = None
        self._cds_subs: dict[str, tuple[str, int]] = {}

    def set_concurrency(self, connections: int, chunk_bytes: int) -> None:
        self.connections = max(1, connections)
        self.chunk_bytes = max(256 * 1024, chunk_bytes)
        self.prefetch_chunks = max(self.connections + 2, 8)

    async def get_session(self) -> aiohttp.ClientSession:
        if self._session is None or self._session.closed:
            connector = aiohttp.TCPConnector(limit=max(64, self.connections * 8), ttl_dns_cache=300)
            timeout = aiohttp.ClientTimeout(total=None, sock_connect=15, sock_read=45)
            self._session = aiohttp.ClientSession(connector=connector, timeout=timeout)
        return self._session

    async def close(self) -> None:
        if self._session and not self._session.closed:
            await self._session.close()

    def _dlna_headers(self, ep: Episode) -> dict[str, str]:
        return {
            "Content-Type": ep.mime_type,
            "Accept-Ranges": "bytes",
            "transferMode.dlna.org": "Streaming",
            "contentFeatures.dlna.org": DLNA_FLAGS,
        }

    def _resolve_ep(self, request: web.Request) -> Episode | None:
        idx_str = request.match_info.get("idx", "")
        pl_str = request.match_info.get("pl_id")
        if not idx_str.isdigit():
            return None
        pl_id = int(pl_str) if (pl_str and pl_str.isdigit()) else None
        return self.dms.resolve_episode(pl_id, int(idx_str))

    async def handle_dms_xml(self, request: web.Request) -> web.Response:
        xml_map = {
            "/dms/device.xml": self.dms.device_xml(),
            "/dms/cds.xml": CDS_SCPD_XML,
            "/dms/cms.xml": CMS_SCPD_XML,
        }
        content = xml_map.get(request.path)
        if content is None:
            return web.Response(status=404, text="Not found")
        if request.method == "HEAD":
            return web.Response(
                status=200,
                headers={"Content-Type": 'text/xml; charset="utf-8"', "Content-Length": str(len(content.encode("utf-8")))},
            )
        return web.Response(text=content, content_type="text/xml", charset="utf-8")

    async def handle_subscribe(self, request: web.Request) -> web.Response:
        svc = request.match_info.get("svc", "")
        if request.method == "SUBSCRIBE":
            existing_sid = request.headers.get("SID")
            cb_hdr = request.headers.get("CALLBACK", "")
            m_cb = re.search(r"<(https?://[^>]+)>", cb_hdr)
            if existing_sid and not m_cb:
                if svc == "cds" and existing_sid not in self._cds_subs:
                    return web.Response(status=412)
                return web.Response(status=200, headers={"SID": existing_sid, "TIMEOUT": "Second-300"})
            sid = existing_sid or f"uuid:{uuid.uuid4()}"
            if svc == "cds" and m_cb:
                self._cds_subs[sid] = (m_cb.group(1), 0)
                asyncio.create_task(self._send_gena_notify(sid))
            return web.Response(status=200, headers={"SID": sid, "TIMEOUT": "Second-300"})
        sid = request.headers.get("SID")
        if sid:
            self._cds_subs.pop(sid, None)
        return web.Response(status=200)

    async def _send_gena_notify(self, sid: str) -> None:
        sub = self._cds_subs.get(sid)
        if not sub:
            return
        cb_url, seq = sub
        self._cds_subs[sid] = (cb_url, seq + 1)
        uid = self.dms.system_update_id
        ids = [f"0,{uid}"] + [f"pl-{pid},{uid}" for pid in self.dms.playlists]
        container_ids = ",".join(ids)
        body = (
            '<?xml version="1.0" encoding="utf-8"?>'
            '<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0">'
            f"<e:property><SystemUpdateID>{self.dms.system_update_id}</SystemUpdateID></e:property>"
            f"<e:property><ContainerUpdateIDs>{xml_escape(container_ids)}</ContainerUpdateIDs></e:property>"
            "</e:propertyset>"
        ).encode("utf-8")
        try:
            session = await self.get_session()
            async with session.request(
                "NOTIFY",
                cb_url,
                data=body,
                headers={
                    "Content-Type": 'text/xml; charset="utf-8"',
                    "NT": "upnp:event",
                    "NTS": "upnp:propchange",
                    "SID": sid,
                    "SEQ": str(seq),
                },
            ) as resp:
                await resp.read()
        except Exception:
            pass

    async def notify_all_cds_subs(self) -> None:
        for sid in list(self._cds_subs):
            await self._send_gena_notify(sid)

    async def handle_cds_post(self, request: web.Request) -> web.Response:
        body = await request.text()
        soap_action = (request.headers.get("SOAPACTION") or "").strip('"')
        action = soap_action.split("#")[-1] if "#" in soap_action else ""
        svc = "urn:schemas-upnp-org:service:ContentDirectory:1"

        if action == "Browse":
            root = ET.fromstring(body)
            obj_id = root.findtext(".//ObjectID", default="0")
            flag = root.findtext(".//BrowseFlag", default="BrowseDirectChildren")
            start = int(root.findtext(".//StartingIndex", default="0") or "0")
            count = int(root.findtext(".//RequestedCount", default="0") or "0")
            didl, returned, total = self.dms.browse(obj_id, flag, start, count)
            payload = soap_ok(
                svc,
                "Browse",
                f"<Result>{xml_escape(didl)}</Result>"
                f"<NumberReturned>{returned}</NumberReturned>"
                f"<TotalMatches>{total}</TotalMatches>"
                "<UpdateID>1</UpdateID>",
            )
            return web.Response(body=payload, content_type="text/xml", charset="utf-8")
        if action == "GetSystemUpdateID":
            return web.Response(body=soap_ok(svc, action, f"<Id>{self.dms.system_update_id}</Id>"), content_type="text/xml", charset="utf-8")
        if action == "GetSearchCapabilities":
            return web.Response(body=soap_ok(svc, action, "<SearchCaps></SearchCaps>"), content_type="text/xml", charset="utf-8")
        if action == "GetSortCapabilities":
            return web.Response(body=soap_ok(svc, action, "<SortCaps></SortCaps>"), content_type="text/xml", charset="utf-8")
        return web.Response(status=404, text="Unsupported SOAP action")

    async def handle_cms_post(self, request: web.Request) -> web.Response:
        soap_action = (request.headers.get("SOAPACTION") or "").strip('"')
        action = soap_action.split("#")[-1] if "#" in soap_action else ""
        svc = "urn:schemas-upnp-org:service:ConnectionManager:1"

        if action == "GetProtocolInfo":
            src = ",".join(f"http-get:*:{m}:*" for m in set(MIME_BY_EXT.values()))
            return web.Response(body=soap_ok(svc, action, f"<Source>{src}</Source><Sink></Sink>"), content_type="text/xml", charset="utf-8")
        if action == "GetCurrentConnectionIDs":
            return web.Response(body=soap_ok(svc, action, "<ConnectionIDs>0</ConnectionIDs>"), content_type="text/xml", charset="utf-8")
        if action == "GetCurrentConnectionInfo":
            return web.Response(
                body=soap_ok(
                    svc,
                    action,
                    "<RcsID>-1</RcsID><AVTransportID>-1</AVTransportID><ProtocolInfo></ProtocolInfo>"
                    "<PeerConnectionManager></PeerConnectionManager><PeerConnectionID>-1</PeerConnectionID>"
                    "<Direction>Output</Direction><Status>OK</Status>",
                ),
                content_type="text/xml",
                charset="utf-8",
            )
        return web.Response(status=404, text="Unsupported SOAP action")

    async def handle_episode(self, request: web.Request) -> web.StreamResponse:
        ep = self._resolve_ep(request)
        if not ep:
            return web.Response(status=404, text="Episode not found")

        session = await self.get_session()
        info = await self.dms.meta_cache.resolve(session, ep)

        if request.method == "HEAD":
            headers = self._dlna_headers(ep)
            if info.size is not None:
                headers["Content-Length"] = str(info.size)
            return web.Response(status=200, headers=headers)

        range_hdr = request.headers.get("Range")
        if info.size is None or not info.accept_ranges:
            return await self._stream_single(request, session, ep, info.final_url, range_hdr)

        if range_hdr:
            parsed = parse_range_header(range_hdr, info.size)
            if parsed is None:
                return web.Response(status=416, headers={"Content-Range": f"bytes */{info.size}"})
            start, end = parsed
            status = 206
        else:
            start, end = 0, info.size - 1
            status = 200

        length = end - start + 1
        headers = self._dlna_headers(ep)
        headers["Content-Length"] = str(length)
        if status == 206:
            headers["Content-Range"] = f"bytes {start}-{end}/{info.size}"

        resp = web.StreamResponse(status=status, headers=headers)
        await resp.prepare(request)

        try:
            local = is_local_source(ep.url)
            if local is not None:
                await self._stream_local_file(local, start, end, resp)
            elif length <= self.chunk_bytes or self.connections <= 1:
                await self._stream_range_direct(session, ep, info.final_url, start, end, resp)
            else:
                await self._stream_range_concurrent(session, ep, info.final_url, start, end, resp)
            await resp.write_eof()
        except (asyncio.CancelledError, ConnectionError, OSError, aiohttp.ClientConnectionError):
            pass
        return resp

    async def _stream_local_file(self, local_path: Path, start: int, end: int, resp: web.StreamResponse) -> None:
        remaining = end - start + 1

        def _open_seek():
            f = open(local_path, "rb")
            f.seek(start)
            return f

        f = await asyncio.to_thread(_open_seek)
        try:
            while remaining > 0:
                to_read = min(STREAM_WRITE_CHUNK, remaining)
                chunk = await asyncio.to_thread(f.read, to_read)
                if not chunk:
                    break
                await resp.write(chunk)
                remaining -= len(chunk)
        finally:
            await asyncio.to_thread(f.close)

    async def _stream_single(
        self,
        request: web.Request,
        session: aiohttp.ClientSession,
        ep: Episode,
        target_url: str,
        range_hdr: str | None,
    ) -> web.StreamResponse:
        req_headers = {"User-Agent": USER_AGENT}
        if range_hdr:
            req_headers["Range"] = range_hdr

        async with session.get(target_url, headers=req_headers, allow_redirects=True) as upstream:
            headers = self._dlna_headers(ep)
            for h in ("Content-Length", "Content-Range"):
                if h in upstream.headers:
                    headers[h] = upstream.headers[h]
            resp = web.StreamResponse(status=upstream.status, headers=headers)
            await resp.prepare(request)
            try:
                async for chunk in upstream.content.iter_chunked(STREAM_WRITE_CHUNK):
                    await resp.write(chunk)
                await resp.write_eof()
            except (asyncio.CancelledError, ConnectionError, OSError, aiohttp.ClientConnectionError):
                pass
            return resp

    async def _stream_range_direct(
        self,
        session: aiohttp.ClientSession,
        ep: Episode,
        target_url: str,
        start: int,
        end: int,
        resp: web.StreamResponse,
    ) -> None:
        url = target_url
        for attempt in range(3):
            try:
                async with session.get(
                    url,
                    headers={"User-Agent": USER_AGENT, "Range": f"bytes={start}-{end}"},
                    allow_redirects=True,
                ) as upstream:
                    if upstream.status in (401, 403, 410) and attempt == 0:
                        self.dms.meta_cache.invalidate(ep.url)
                        url = (await self.dms.meta_cache.resolve(session, ep)).final_url
                        continue
                    upstream.raise_for_status()
                    async for chunk in upstream.content.iter_chunked(STREAM_WRITE_CHUNK):
                        await resp.write(chunk)
                    return
            except (aiohttp.ClientError, asyncio.TimeoutError):
                if attempt == 2:
                    raise
                await asyncio.sleep(0.3 * (attempt + 1))

    async def _fetch_chunk(
        self,
        session: aiohttp.ClientSession,
        ep: Episode,
        target_url: str,
        c_start: int,
        c_end: int,
    ) -> bytes:
        expected = c_end - c_start + 1
        url = target_url
        for attempt in range(4):
            try:
                async with session.get(
                    url,
                    headers={"User-Agent": USER_AGENT, "Range": f"bytes={c_start}-{c_end}"},
                    allow_redirects=True,
                ) as upstream:
                    if upstream.status in (401, 403, 410) and attempt == 0:
                        self.dms.meta_cache.invalidate(ep.url)
                        url = (await self.dms.meta_cache.resolve(session, ep)).final_url
                        continue
                    upstream.raise_for_status()
                    data = await upstream.read()
                    if len(data) == expected:
                        return data
                    if len(data) > expected:
                        return data[:expected]
            except (aiohttp.ClientError, asyncio.TimeoutError):
                if attempt == 3:
                    raise
            await asyncio.sleep(0.25 * (attempt + 1))
        raise aiohttp.ClientError(f"Incomplete chunk {c_start}-{c_end}")

    async def _stream_range_concurrent(
        self,
        session: aiohttp.ClientSession,
        ep: Episode,
        target_url: str,
        start: int,
        end: int,
        resp: web.StreamResponse,
    ) -> None:
        chunks: list[tuple[int, int]] = []
        pos = start
        while pos <= end:
            c_end = min(end, pos + self.chunk_bytes - 1)
            chunks.append((pos, c_end))
            pos = c_end + 1

        total_chunks = len(chunks)
        sem = asyncio.Semaphore(self.connections)
        chunk_data: dict[int, bytes] = {}
        chunk_errors: dict[int, BaseException] = {}
        chunk_events: dict[int, asyncio.Event] = {i: asyncio.Event() for i in range(1, total_chunks)}
        window_cond = asyncio.Condition()
        next_to_write = 0

        async def _worker(idx: int, c_start: int, c_end: int) -> None:
            try:
                async with window_cond:
                    await window_cond.wait_for(lambda: idx <= next_to_write + self.prefetch_chunks)
                async with sem:
                    chunk_data[idx] = await self._fetch_chunk(session, ep, target_url, c_start, c_end)
            except BaseException as exc:
                chunk_errors[idx] = exc
            finally:
                chunk_events[idx].set()

        tasks = [
            asyncio.create_task(_worker(idx, chunks[idx][0], chunks[idx][1]))
            for idx in range(1, total_chunks)
        ]

        try:
            await self._stream_range_direct(session, ep, target_url, chunks[0][0], chunks[0][1], resp)
            async with window_cond:
                next_to_write = 1
                window_cond.notify_all()

            for idx in range(1, total_chunks):
                await chunk_events[idx].wait()
                if idx in chunk_errors:
                    raise chunk_errors[idx]
                await resp.write(chunk_data.pop(idx))
                async with window_cond:
                    next_to_write = idx + 1
                    window_cond.notify_all()
        finally:
            for t in tasks:
                if not t.done():
                    t.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            chunk_data.clear()

    def build_web_app(self) -> web.Application:
        app = web.Application()
        app.router.add_route("GET", "/dms/device.xml", self.handle_dms_xml)
        app.router.add_route("HEAD", "/dms/device.xml", self.handle_dms_xml)
        app.router.add_route("GET", "/dms/cds.xml", self.handle_dms_xml)
        app.router.add_route("HEAD", "/dms/cds.xml", self.handle_dms_xml)
        app.router.add_route("GET", "/dms/cms.xml", self.handle_dms_xml)
        app.router.add_route("HEAD", "/dms/cms.xml", self.handle_dms_xml)
        app.router.add_route("SUBSCRIBE", "/dms/event/{svc}", self.handle_subscribe)
        app.router.add_route("UNSUBSCRIBE", "/dms/event/{svc}", self.handle_subscribe)
        app.router.add_route("POST", "/dms/control/cds", self.handle_cds_post)
        app.router.add_route("POST", "/dms/control/cms", self.handle_cms_post)
        app.router.add_route("GET", r"/pl/{pl_id:\d+}/ep/{idx:\d+}{tail:(?:(?:/|\.)[^/]+)?}", self.handle_episode)
        app.router.add_route("HEAD", r"/pl/{pl_id:\d+}/ep/{idx:\d+}{tail:(?:(?:/|\.)[^/]+)?}", self.handle_episode)
        app.router.add_route("GET", r"/ep/{idx:\d+}{tail:(?:(?:/|\.)[^/]+)?}", self.handle_episode)
        app.router.add_route("HEAD", r"/ep/{idx:\d+}{tail:(?:(?:/|\.)[^/]+)?}", self.handle_episode)
        return app


class AsyncServerThread:
    """Runs the aiohttp.web server in a dedicated background asyncio thread."""

    def __init__(self, proxy_app: ConcurrentProxyApp, host: str, port: int) -> None:
        self.proxy_app = proxy_app
        self.host = host
        self.port = port
        self.actual_port: int = port
        self._ready = threading.Event()
        self._error: BaseException | None = None
        self._loop: asyncio.AbstractEventLoop | None = None
        self._stop_fut: asyncio.Future[None] | None = None
        self._thread = threading.Thread(target=self._run, daemon=True)

    def _run(self) -> None:
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        self._loop = loop
        try:
            loop.run_until_complete(self._main(loop))
        except BaseException as exc:
            self._error = exc
            self._ready.set()
        finally:
            loop.close()

    async def _main(self, loop: asyncio.AbstractEventLoop) -> None:
        runner = web.AppRunner(self.proxy_app.build_web_app(), access_log=None)
        await runner.setup()
        reuse = sys.platform != "win32"
        try:
            site = web.TCPSite(runner, self.host, self.port, reuse_address=reuse)
            await site.start()
        except OSError:
            site = web.TCPSite(runner, self.host, 0, reuse_address=reuse)
            await site.start()

        sockets = site._server.sockets if site._server else []
        if sockets:
            self.actual_port = sockets[0].getsockname()[1]

        self._stop_fut = loop.create_future()
        self._ready.set()
        try:
            await self._stop_fut
        finally:
            await self.proxy_app.close()
            await runner.cleanup()

    def start(self) -> int:
        self._thread.start()
        self._ready.wait()
        if self._error:
            raise self._error
        return self.actual_port

    def notify_cds_change(self) -> None:
        if self._loop and self._stop_fut and not self._stop_fut.done():
            self._loop.call_soon_threadsafe(
                lambda: asyncio.create_task(self.proxy_app.notify_all_cds_subs())
            )

    def stop(self) -> None:
        if self._loop and self._stop_fut and not self._stop_fut.done():
            self._loop.call_soon_threadsafe(self._stop_fut.set_result, None)
        self._thread.join(timeout=5.0)
