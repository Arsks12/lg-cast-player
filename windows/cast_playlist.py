#!/usr/bin/env python3
"""Push an M3U playlist or direct URL to an LG webOS TV via DLNA.

Uses aiohttp with concurrent HTTP Range connections for fast streaming over
slow/throttled remote links, exposes an aiohttp.web DLNA Media Server
(ContentDirectory + SSDP) so episodes can be browsed inside LG Media Player,
and controls playback via UPnP AVTransport.
"""

from __future__ import annotations

import argparse
import asyncio
from dataclasses import dataclass
from email.utils import formatdate
import json
from pathlib import Path
import re
import socket
import ssl
import struct
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape as xml_escape

import aiohttp
from aiohttp import web


USER_AGENT = "Mozilla/5.0"
DLNA_FLAGS = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
STREAM_WRITE_CHUNK = 64 * 1024
SSDP_ADDR = "239.255.255.250"
SSDP_PORT = 1900

MIME_BY_EXT = {
    ".mkv": "video/x-matroska",
    ".mp4": "video/mp4",
    ".m4v": "video/mp4",
    ".mov": "video/mp4",
    ".webm": "video/webm",
    ".avi": "video/x-msvideo",
    ".ts": "video/mp2ts",
    ".m2ts": "video/mp2ts",
    ".m3u8": "application/vnd.apple.mpegurl",
}

CDS_SCPD_XML = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action>
      <name>Browse</name>
      <argumentList>
        <argument><name>ObjectID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ObjectID</relatedStateVariable></argument>
        <argument><name>BrowseFlag</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_BrowseFlag</relatedStateVariable></argument>
        <argument><name>Filter</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Filter</relatedStateVariable></argument>
        <argument><name>StartingIndex</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Index</relatedStateVariable></argument>
        <argument><name>RequestedCount</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>
        <argument><name>SortCriteria</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SortCriteria</relatedStateVariable></argument>
        <argument><name>Result</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Result</relatedStateVariable></argument>
        <argument><name>NumberReturned</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>
        <argument><name>TotalMatches</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>
        <argument><name>UpdateID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_UpdateID</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetSearchCapabilities</name>
      <argumentList><argument><name>SearchCaps</name><direction>out</direction><relatedStateVariable>SearchCapabilities</relatedStateVariable></argument></argumentList>
    </action>
    <action>
      <name>GetSortCapabilities</name>
      <argumentList><argument><name>SortCaps</name><direction>out</direction><relatedStateVariable>SortCapabilities</relatedStateVariable></argument></argumentList>
    </action>
    <action>
      <name>GetSystemUpdateID</name>
      <argumentList><argument><name>Id</name><direction>out</direction><relatedStateVariable>SystemUpdateID</relatedStateVariable></argument></argumentList>
    </action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ObjectID</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Result</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_BrowseFlag</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Filter</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_SortCriteria</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Index</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Count</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_UpdateID</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>SearchCapabilities</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>SortCapabilities</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>SystemUpdateID</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>ContainerUpdateIDs</name><dataType>string</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""

CMS_SCPD_XML = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action>
      <name>GetProtocolInfo</name>
      <argumentList>
        <argument><name>Source</name><direction>out</direction><relatedStateVariable>SourceProtocolInfo</relatedStateVariable></argument>
        <argument><name>Sink</name><direction>out</direction><relatedStateVariable>SinkProtocolInfo</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetCurrentConnectionIDs</name>
      <argumentList><argument><name>ConnectionIDs</name><direction>out</direction><relatedStateVariable>CurrentConnectionIDs</relatedStateVariable></argument></argumentList>
    </action>
    <action>
      <name>GetCurrentConnectionInfo</name>
      <argumentList>
        <argument><name>ConnectionID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>
        <argument><name>RcsID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_RcsID</relatedStateVariable></argument>
        <argument><name>AVTransportID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_AVTransportID</relatedStateVariable></argument>
        <argument><name>ProtocolInfo</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ProtocolInfo</relatedStateVariable></argument>
        <argument><name>PeerConnectionManager</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionManager</relatedStateVariable></argument>
        <argument><name>PeerConnectionID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>
        <argument><name>Direction</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Direction</relatedStateVariable></argument>
        <argument><name>Status</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionStatus</relatedStateVariable></argument>
      </argumentList>
    </action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="yes"><name>SourceProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>SinkProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>CurrentConnectionIDs</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ConnectionStatus</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ConnectionManager</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Direction</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ConnectionID</name><dataType>i4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_AVTransportID</name><dataType>i4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_RcsID</name><dataType>i4</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""


@dataclass(frozen=True)
class Episode:
    index: int
    title: str
    url: str
    ext: str
    mime_type: str


@dataclass(frozen=True)
class PlaylistGroup:
    pl_id: int
    title: str
    episodes: list[Episode]


@dataclass(frozen=True)
class UpstreamInfo:
    final_url: str
    size: int | None
    accept_ranges: bool
    filename: str | None
    content_type: str | None


@dataclass(frozen=True)
class DLNADevice:
    ip: str
    friendly_name: str
    manufacturer: str
    location: str
    av_transport_url: str
    rendering_control_url: str | None


def is_local_source(source: str) -> Path | None:
    if source.lower().startswith("file://"):
        parsed = urllib.parse.urlparse(source)
        p = Path(urllib.request.url2pathname(parsed.path))
        return p if p.is_file() else None
    if source.lower().startswith(("http://", "https://")):
        return None
    p = Path(source)
    return p if p.is_file() else None


def detect_ext_and_mime(url: str, filename: str | None = None, content_type: str | None = None) -> tuple[str, str]:
    local = is_local_source(url)
    path_str = local.name if local else urllib.parse.urlparse(url).path
    for cand in (filename or "", path_str):
        lower = cand.lower()
        for ext, mime in MIME_BY_EXT.items():
            if lower.endswith(ext):
                return ext, mime
    if content_type:
        ct = content_type.split(";", 1)[0].strip().lower()
        if ct in ("video/mp4", "application/mp4"):
            return ".mp4", "video/mp4"
        if ct in ("video/matroska", "video/x-matroska"):
            return ".mkv", "video/x-matroska"
        if ct in ("video/mp2t", "video/mp2ts"):
            return ".ts", "video/mp2ts"
    return ".mkv", "video/x-matroska"


def parse_m3u(path: str) -> list[Episode]:
    episodes: list[Episode] = []
    pending_title: str | None = None
    base_dir = Path(path).resolve().parent

    with open(path, "r", encoding="utf-8-sig") as f:
        for raw_line in f:
            line = raw_line.strip()
            if not line:
                continue
            if line.startswith("#EXTINF"):
                if "," in line:
                    pending_title = line.split(",", 1)[1].strip()
                continue
            if line.startswith("#"):
                continue

            resolved = line
            if not line.lower().startswith(("http://", "https://", "file://")):
                cand = Path(line)
                if not cand.is_absolute() and (base_dir / cand).is_file():
                    resolved = str((base_dir / cand).resolve())

            local = is_local_source(resolved)
            ext, mime = detect_ext_and_mime(resolved)
            idx = len(episodes) + 1
            title = pending_title or (local.stem if local else f"Episode {idx}")
            episodes.append(Episode(index=idx, title=title, url=resolved, ext=ext, mime_type=mime))
            pending_title = None

    return episodes


def save_m3u(path: str, episodes: list[Episode]) -> None:
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write("#EXTM3U\n")
        for ep in episodes:
            f.write(f"#EXTINF:-1,{ep.title}\n{ep.url}\n")


def get_lan_ip_for(target_ip: str | None) -> str:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect((target_ip or "8.8.8.8", 1900))
        return sock.getsockname()[0]
    finally:
        sock.close()


def parse_hms(hms: str | None) -> int:
    if not hms or hms in ("NOT_IMPLEMENTED", ""):
        return 0
    parts = hms.split(":")
    if len(parts) != 3:
        return 0
    try:
        return int(parts[0]) * 3600 + int(parts[1]) * 60 + int(float(parts[2]))
    except ValueError:
        return 0


def format_hms(seconds: int) -> str:
    seconds = max(0, int(seconds))
    h, rem = divmod(seconds, 3600)
    m, s = divmod(rem, 60)
    return f"{h:02d}:{m:02d}:{s:02d}"


def parse_seek_target(text: str) -> str | None:
    text = text.strip()
    if re.fullmatch(r"\d+", text):
        return format_hms(int(text))
    parts = text.split(":")
    if len(parts) == 2 and all(p.isdigit() for p in parts):
        return format_hms(int(parts[0]) * 60 + int(parts[1]))
    if len(parts) == 3 and all(p.isdigit() for p in parts):
        return f"{int(parts[0]):02d}:{int(parts[1]):02d}:{int(parts[2]):02d}"
    return None


def parse_range_header(range_hdr: str, total_size: int) -> tuple[int, int] | None:
    m = re.fullmatch(r"bytes=(\d*)-(\d*)", range_hdr.strip())
    if not m:
        return None
    s_raw, e_raw = m.groups()
    if not s_raw and not e_raw:
        return None
    if not s_raw:
        suffix = int(e_raw)
        if suffix <= 0:
            return None
        start = max(0, total_size - suffix)
        end = total_size - 1
    else:
        start = int(s_raw)
        end = int(e_raw) if e_raw else total_size - 1
    if start >= total_size or start > end:
        return None
    return start, min(end, total_size - 1)


def build_didl_item(
    item_id: str,
    parent_id: str,
    title: str,
    uri: str,
    mime_type: str,
    size: int | None = None,
) -> str:
    safe_uri = xml_escape(uri)
    safe_title = xml_escape(title)
    size_attr = f' size="{size}"' if size is not None else ""
    return (
        f'<item id="{xml_escape(item_id)}" parentID="{xml_escape(parent_id)}" restricted="1">'
        f"<dc:title>{safe_title}</dc:title>"
        "<upnp:class>object.item.videoItem</upnp:class>"
        f'<res protocolInfo="http-get:*:{mime_type}:{DLNA_FLAGS}"{size_attr}>{safe_uri}</res>'
        "</item>"
    )


def build_didl_container(container_id: str, parent_id: str, title: str, child_count: int) -> str:
    return (
        f'<container id="{xml_escape(container_id)}" parentID="{xml_escape(parent_id)}" '
        f'restricted="1" searchable="0" childCount="{child_count}">'
        f"<dc:title>{xml_escape(title)}</dc:title>"
        "<upnp:class>object.container.storageFolder</upnp:class>"
        "</container>"
    )


def wrap_didl(inner_xml: str) -> str:
    return (
        '<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" '
        'xmlns:dc="http://purl.org/dc/elements/1.1/" '
        'xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">'
        f"{inner_xml}"
        "</DIDL-Lite>"
    )


def discover_renderers(timeout: float = 3.0, target_ip: str | None = None) -> list[DLNADevice]:
    msg = (
        "M-SEARCH * HTTP/1.1\r\n"
        f"HOST: {SSDP_ADDR}:{SSDP_PORT}\r\n"
        'MAN: "ssdp:discover"\r\n'
        "MX: 2\r\n"
        "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n"
    ).encode("ascii")

    locations: dict[str, str] = {}
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    sock.settimeout(timeout)
    try:
        sock.sendto(msg, (SSDP_ADDR, SSDP_PORT))
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                data, addr = sock.recvfrom(4096)
            except socket.timeout:
                break
            if target_ip and addr[0] != target_ip:
                continue
            text = data.decode("utf-8", errors="ignore")
            m = re.search(r"(?im)^LOCATION:\s*(.+)$", text)
            if m:
                locations[m.group(1).strip()] = addr[0]
    finally:
        sock.close()

    devices: list[DLNADevice] = []
    for loc, ip in locations.items():
        dev = fetch_device_info(loc, ip)
        if dev:
            devices.append(dev)
    return devices


def fetch_device_info(location: str, ip: str) -> DLNADevice | None:
    try:
        with urllib.request.urlopen(location, timeout=4) as resp:
            xml_bytes = resp.read()
    except Exception:
        return None

    try:
        root = ET.fromstring(xml_bytes)
    except ET.ParseError:
        return None

    ns = {"upnp": "urn:schemas-upnp-org:device-1-0"}
    device_el = root.find("upnp:device", ns)
    if device_el is None:
        return None

    friendly = (device_el.findtext("upnp:friendlyName", default="Unknown", namespaces=ns) or "Unknown").strip()
    manufacturer = (device_el.findtext("upnp:manufacturer", default="", namespaces=ns) or "").strip()

    av_url = None
    rc_url = None
    for svc in device_el.findall(".//upnp:service", ns):
        svc_type = svc.findtext("upnp:serviceType", default="", namespaces=ns)
        ctrl = svc.findtext("upnp:controlURL", default="", namespaces=ns).strip()
        if not ctrl:
            continue
        if "AVTransport" in svc_type:
            av_url = urllib.parse.urljoin(location, ctrl)
        elif "RenderingControl" in svc_type:
            rc_url = urllib.parse.urljoin(location, ctrl)

    if not av_url:
        return None

    return DLNADevice(
        ip=ip,
        friendly_name=friendly,
        manufacturer=manufacturer,
        location=location,
        av_transport_url=av_url,
        rendering_control_url=rc_url,
    )


class DLNAClient:
    AV_SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"
    RC_SERVICE = "urn:schemas-upnp-org:service:RenderingControl:1"

    def __init__(self, device: DLNADevice) -> None:
        self.device = device
        self._lock = threading.Lock()

    def _soap(self, control_url: str, service: str, action: str, inner_xml: str, timeout: float = 45.0) -> ET.Element:
        envelope = (
            '<?xml version="1.0" encoding="utf-8"?>'
            '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
            's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">'
            "<s:Body>"
            f'<u:{action} xmlns:u="{service}">{inner_xml}</u:{action}>'
            "</s:Body>"
            "</s:Envelope>"
        ).encode("utf-8")

        req = urllib.request.Request(
            control_url,
            data=envelope,
            headers={
                "Content-Type": 'text/xml; charset="utf-8"',
                "SOAPACTION": f'"{service}#{action}"',
            },
        )
        with self._lock:
            try:
                with urllib.request.urlopen(req, timeout=timeout) as resp:
                    body = resp.read()
            except urllib.error.HTTPError as exc:
                err_body = exc.read().decode("utf-8", errors="replace")
                code_m = re.search(r"<errorCode>(\d+)</errorCode>", err_body)
                desc_m = re.search(r"<errorDescription>([^<]+)</errorDescription>", err_body)
                detail = (
                    f"UPnP {code_m.group(1)}: {desc_m.group(1)}"
                    if code_m and desc_m
                    else f"HTTP {exc.code}"
                )
                raise RuntimeError(f"{action} failed ({detail})") from exc

        return ET.fromstring(body)

    def _av(self, action: str, inner_xml: str, timeout: float = 45.0) -> ET.Element:
        return self._soap(self.device.av_transport_url, self.AV_SERVICE, action, inner_xml, timeout=timeout)

    def set_av_transport_uri(self, uri: str, title: str, mime_type: str, size: int | None = None) -> None:
        didl = wrap_didl(build_didl_item("0", "-1", title, uri, mime_type, size=size))
        self._av(
            "SetAVTransportURI",
            f"<InstanceID>0</InstanceID><CurrentURI>{xml_escape(uri)}</CurrentURI>"
            f"<CurrentURIMetaData>{xml_escape(didl)}</CurrentURIMetaData>",
        )

    def set_next_av_transport_uri(self, uri: str, title: str, mime_type: str, size: int | None = None) -> None:
        didl = wrap_didl(build_didl_item("0", "-1", title, uri, mime_type, size=size))
        self._av(
            "SetNextAVTransportURI",
            f"<InstanceID>0</InstanceID><NextURI>{xml_escape(uri)}</NextURI>"
            f"<NextURIMetaData>{xml_escape(didl)}</NextURIMetaData>",
        )

    def play(self) -> None:
        self._av("Play", "<InstanceID>0</InstanceID><Speed>1</Speed>", timeout=60.0)

    def pause(self) -> None:
        self._av("Pause", "<InstanceID>0</InstanceID>")

    def notify_cds_change(self) -> None:
        if self._loop and self._stop_fut and not self._stop_fut.done():
            self._loop.call_soon_threadsafe(
                lambda: asyncio.create_task(self.proxy_app.notify_all_cds_subs())
            )

    def stop(self) -> None:
        self._av("Stop", "<InstanceID>0</InstanceID>")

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
        self._av("Seek", f"<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>{xml_escape(target_hms)}</Target>")

    def get_subtitle(self) -> bool | None:
        if not self.device.rendering_control_url:
            return None
        root = self._soap(
            self.device.rendering_control_url,
            self.RC_SERVICE,
            "X_GetSubtitle",
            "<InstanceID>0</InstanceID>",
            timeout=10.0,
        )
        val = (root.findtext(".//CurrentSubtitle", default="") or "").strip().upper()
        if val == "ON":
            return True
        if val == "OFF":
            return False
        return None

    def set_subtitle(self, enabled: bool) -> None:
        if not self.device.rendering_control_url:
            raise RuntimeError("RenderingControl service unavailable on TV")
        desired = "ON" if enabled else "OFF"
        self._soap(
            self.device.rendering_control_url,
            self.RC_SERVICE,
            "X_SetSubtitle",
            f"<InstanceID>0</InstanceID><DesiredSubtitle>{desired}</DesiredSubtitle>",
        )

    def get_volume(self) -> int:
        if not self.device.rendering_control_url:
            return 0
        root = self._soap(
            self.device.rendering_control_url,
            self.RC_SERVICE,
            "GetVolume",
            "<InstanceID>0</InstanceID><Channel>Master</Channel>",
            timeout=10.0,
        )
        val = root.findtext(".//CurrentVolume", default="0")
        return int(val) if val.isdigit() else 0

    def set_volume(self, volume: int) -> None:
        if not self.device.rendering_control_url:
            raise RuntimeError("RenderingControl service unavailable on TV")
        vol = max(0, min(100, int(volume)))
        self._soap(
            self.device.rendering_control_url,
            self.RC_SERVICE,
            "SetVolume",
            f"<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>{vol}</DesiredVolume>",
            timeout=10.0,
        )

    def get_mute(self) -> bool:
        if not self.device.rendering_control_url:
            return False
        root = self._soap(
            self.device.rendering_control_url,
            self.RC_SERVICE,
            "GetMute",
            "<InstanceID>0</InstanceID><Channel>Master</Channel>",
            timeout=10.0,
        )
        return root.findtext(".//CurrentMute", default="0") in ("1", "true", "True")

    def set_mute(self, muted: bool) -> None:
        if not self.device.rendering_control_url:
            raise RuntimeError("RenderingControl service unavailable on TV")
        val = "1" if muted else "0"
        self._soap(
            self.device.rendering_control_url,
            self.RC_SERVICE,
            "SetMute",
            f"<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredMute>{val}</DesiredMute>",
            timeout=10.0,
        )

    def get_transport_info(self) -> dict[str, str]:
        root = self._av("GetTransportInfo", "<InstanceID>0</InstanceID>", timeout=10.0)
        return {
            "state": root.findtext(".//CurrentTransportState", default="UNKNOWN"),
            "status": root.findtext(".//CurrentTransportStatus", default="UNKNOWN"),
        }

    def get_position_info(self) -> dict[str, str]:
        root = self._av("GetPositionInfo", "<InstanceID>0</InstanceID>", timeout=10.0)
        return {
            "rel_time": root.findtext(".//RelTime", default="00:00:00"),
            "duration": root.findtext(".//TrackDuration", default="00:00:00"),
            "uri": root.findtext(".//TrackURI", default=""),
        }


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
        ext, mime = detect_ext_and_mime(str(local))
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
    info = probe_url_sync(url)
    ext, mime = detect_ext_and_mime(url, filename=info.filename, content_type=info.content_type)
    title = title_override or (Path(info.filename).stem if info.filename else "Direct Stream")
    return Episode(index=1, title=title, url=url, ext=ext, mime_type=mime), info


class MediaServerConfig:
    """UPnP MediaServer metadata and multi-playlist ContentDirectory Browse builder."""

    def __init__(
        self,
        server_name: str,
        playlist_title: str,
        episodes: list[Episode],
        base_url: str,
        meta_cache: UpstreamMetaCache,
    ) -> None:
        self.udn = f"uuid:{uuid.uuid5(uuid.NAMESPACE_DNS, f'{server_name}-{playlist_title}')}"
        self.server_name = server_name
        self.playlist_title = playlist_title
        self.base_url = base_url
        self.meta_cache = meta_cache
        self.playlists: dict[int, PlaylistGroup] = {
            1: PlaylistGroup(pl_id=1, title=playlist_title, episodes=list(episodes))
        }
        self.active_pl_id: int = 1
        self.system_update_id: int = 1

    def update_playlists(self, playlists: list[PlaylistGroup], active_pl_id: int | None = None) -> None:
        self.playlists = {pl.pl_id: pl for pl in playlists}
        if active_pl_id is not None and active_pl_id in self.playlists:
            self.active_pl_id = active_pl_id
        elif self.playlists:
            self.active_pl_id = next(iter(self.playlists))
        self.system_update_id += 1

    def update_episodes(self, episodes: list[Episode], playlist_title: str | None = None) -> None:
        title = playlist_title or self.playlist_title
        self.playlist_title = title
        self.playlists = {1: PlaylistGroup(pl_id=1, title=title, episodes=list(episodes))}
        self.active_pl_id = 1
        self.system_update_id += 1

    def resolve_episode(self, pl_id: int | None, idx: int) -> Episode | None:
        pid = self.active_pl_id if pl_id is None else pl_id
        pl = self.playlists.get(pid)
        if not pl:
            return None
        for ep in pl.episodes:
            if ep.index == idx:
                return ep
        return None

    def ep_uri(self, ep: Episode, pl_id: int | None = None) -> str:
        pid = self.active_pl_id if pl_id is None else pl_id
        return f"{self.base_url}/pl/{pid}/ep/{ep.index}{ep.ext}"

    def device_xml(self) -> str:
        return (
            '<?xml version="1.0" encoding="utf-8"?>'
            '<root xmlns="urn:schemas-upnp-org:device-1-0" '
            'xmlns:dlna="urn:schemas-dlna-org:device-1-0">'
            "<specVersion><major>1</major><minor>0</minor></specVersion>"
            "<device>"
            "<deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>"
            f"<friendlyName>{xml_escape(self.server_name)}</friendlyName>"
            "<manufacturer>LG-Cast</manufacturer>"
            "<modelName>Python DLNA Playlist Server</modelName>"
            "<modelNumber>1.0</modelNumber>"
            f"<UDN>{self.udn}</UDN>"
            "<dlna:X_DLNADOC>DMS-1.50</dlna:X_DLNADOC>"
            "<serviceList>"
            "<service>"
            "<serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>"
            "<serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>"
            "<SCPDURL>/dms/cds.xml</SCPDURL>"
            "<controlURL>/dms/control/cds</controlURL>"
            "<eventSubURL>/dms/event/cds</eventSubURL>"
            "</service>"
            "<service>"
            "<serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>"
            "<serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>"
            "<SCPDURL>/dms/cms.xml</SCPDURL>"
            "<controlURL>/dms/control/cms</controlURL>"
            "<eventSubURL>/dms/event/cms</eventSubURL>"
            "</service>"
            "</serviceList>"
            "</device>"
            "</root>"
        )

    def browse(self, object_id: str, browse_flag: str, start: int, count: int) -> tuple[str, int, int]:
        pl_list = list(self.playlists.values())
        if browse_flag == "BrowseMetadata":
            if object_id == "0":
                return wrap_didl(build_didl_container("0", "-1", "Root", len(pl_list))), 1, 1
            if object_id == "1":
                pl = self.playlists.get(self.active_pl_id)
                if pl:
                    return wrap_didl(build_didl_container("1", "0", pl.title, len(pl.episodes))), 1, 1
            m_pl = re.fullmatch(r"pl-(\d+)", object_id)
            if m_pl:
                pl = self.playlists.get(int(m_pl.group(1)))
                if pl:
                    return wrap_didl(build_didl_container(object_id, "0", pl.title, len(pl.episodes))), 1, 1
            m_ep = re.fullmatch(r"(?:pl-(\d+)-)?ep-(\d+)", object_id)
            if m_ep:
                pid = int(m_ep.group(1)) if m_ep.group(1) else self.active_pl_id
                ep = self.resolve_episode(pid, int(m_ep.group(2)))
                if ep:
                    cached = self.meta_cache.get_cached(ep.url)
                    size = cached.size if cached else None
                    return (
                        wrap_didl(build_didl_item(object_id, f"pl-{pid}", ep.title, self.ep_uri(ep, pid), ep.mime_type, size=size)),
                        1,
                        1,
                    )
            return wrap_didl(""), 0, 0

        if object_id == "0":
            total = len(pl_list)
            sliced_pls = pl_list[start : start + count] if count > 0 else pl_list[start:]
            items = [build_didl_container(f"pl-{pl.pl_id}", "0", pl.title, len(pl.episodes)) for pl in sliced_pls]
            return wrap_didl("".join(items)), len(items), total

        pid: int | None = None
        if object_id == "1":
            pid = self.active_pl_id
        else:
            m_pl = re.fullmatch(r"pl-(\d+)", object_id)
            if m_pl:
                pid = int(m_pl.group(1))

        if pid is not None and pid in self.playlists:
            pl = self.playlists[pid]
            total = len(pl.episodes)
            sliced_eps = pl.episodes[start : start + count] if count > 0 else pl.episodes[start:]
            xml_items = []
            for ep in sliced_eps:
                cached = self.meta_cache.get_cached(ep.url)
                size = cached.size if cached else None
                xml_items.append(
                    build_didl_item(
                        f"pl-{pid}-ep-{ep.index}",
                        f"pl-{pid}",
                        ep.title,
                        self.ep_uri(ep, pid),
                        ep.mime_type,
                        size=size,
                    )
                )
            return wrap_didl("".join(xml_items)), len(xml_items), total

        return wrap_didl(""), 0, 0


class SSDPAdvertiser:
    """Responds to SSDP M-SEARCH and broadcasts ssdp:alive for MediaServer:1."""

    SEARCH_TARGETS = (
        "upnp:rootdevice",
        "urn:schemas-upnp-org:device:MediaServer:1",
        "urn:schemas-upnp-org:service:ContentDirectory:1",
        "urn:schemas-upnp-org:service:ConnectionManager:1",
    )

    def __init__(self, dms: MediaServerConfig, lan_ip: str) -> None:
        self.dms = dms
        self.lan_ip = lan_ip
        self.location = f"{dms.base_url}/dms/device.xml"
        self._stop = threading.Event()
        self._threads: list[threading.Thread] = []

    def _service_entries(self) -> list[tuple[str, str]]:
        udn = self.dms.udn
        entries = [(udn, udn)]
        for st in self.SEARCH_TARGETS:
            entries.append((st, f"{udn}::{st}"))
        return entries

    def _send_notify(self, sock: socket.socket, nts: str) -> None:
        for nt, usn in self._service_entries():
            pkt = (
                "NOTIFY * HTTP/1.1\r\n"
                f"HOST: {SSDP_ADDR}:{SSDP_PORT}\r\n"
                "CACHE-CONTROL: max-age=1800\r\n"
                f"LOCATION: {self.location}\r\n"
                f"NT: {nt}\r\n"
                f"NTS: {nts}\r\n"
                "SERVER: Windows/10 UPnP/1.0 DLNADOC/1.50 LG-Cast/1.0\r\n"
                f"USN: {usn}\r\n\r\n"
            ).encode("ascii")
            try:
                sock.sendto(pkt, (SSDP_ADDR, SSDP_PORT))
            except OSError:
                pass

    def _reply_msearch(self, sock: socket.socket, addr: tuple[str, int], st_req: str) -> None:
        for nt, usn in self._service_entries():
            if st_req in ("ssdp:all", nt):
                pkt = (
                    "HTTP/1.1 200 OK\r\n"
                    "CACHE-CONTROL: max-age=1800\r\n"
                    f"DATE: {formatdate(usegmt=True)}\r\n"
                    "EXT:\r\n"
                    f"LOCATION: {self.location}\r\n"
                    "SERVER: Windows/10 UPnP/1.0 DLNADOC/1.50 LG-Cast/1.0\r\n"
                    f"ST: {nt}\r\n"
                    f"USN: {usn}\r\n\r\n"
                ).encode("ascii")
                try:
                    sock.sendto(pkt, addr)
                except OSError:
                    pass

    def _listen_loop(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.settimeout(1.0)
        try:
            sock.bind(("", SSDP_PORT))
            mreq = struct.pack("4s4s", socket.inet_aton(SSDP_ADDR), socket.inet_aton(self.lan_ip))
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
        except OSError:
            sock.close()
            return

        try:
            while not self._stop.is_set():
                try:
                    data, addr = sock.recvfrom(4096)
                except socket.timeout:
                    continue
                text = data.decode("utf-8", errors="ignore")
                if not text.startswith("M-SEARCH"):
                    continue
                m = re.search(r"(?im)^ST:\s*(.+)$", text)
                if m:
                    self._reply_msearch(sock, addr, m.group(1).strip())
        finally:
            sock.close()

    def _announce_loop(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
        try:
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(self.lan_ip))
            while not self._stop.is_set():
                self._send_notify(sock, "ssdp:alive")
                self._stop.wait(30.0)
            self._send_notify(sock, "ssdp:byebye")
        except OSError:
            pass
        finally:
            sock.close()

    def start(self) -> None:
        self.location = f"{self.dms.base_url}/dms/device.xml"
        for target in (self._listen_loop, self._announce_loop):
            t = threading.Thread(target=target, daemon=True)
            t.start()
            self._threads.append(t)

    def notify_cds_change(self) -> None:
        if self._loop and self._stop_fut and not self._stop_fut.done():
            self._loop.call_soon_threadsafe(
                lambda: asyncio.create_task(self.proxy_app.notify_all_cds_subs())
            )

    def stop(self) -> None:
        self._stop.set()
        for t in self._threads:
            t.join(timeout=1.5)


def soap_ok(service: str, action: str, inner_xml: str) -> bytes:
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
        self._cds_subs: dict[str, tuple[str, int]] = {}  # sid -> (callback_url, seq)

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
        path = request.path
        xml_map = {
            "/dms/device.xml": self.dms.device_xml(),
            "/dms/cds.xml": CDS_SCPD_XML,
            "/dms/cms.xml": CMS_SCPD_XML,
        }
        content = xml_map.get(path)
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
                return web.Response(
                    status=200,
                    headers={"SID": existing_sid, "TIMEOUT": "Second-300"},
                )
            sid = existing_sid or f"uuid:{uuid.uuid4()}"
            if svc == "cds" and m_cb:
                self._cds_subs[sid] = (m_cb.group(1), 0)
                asyncio.create_task(self._send_gena_notify(sid))
            return web.Response(
                status=200,
                headers={"SID": sid, "TIMEOUT": "Second-300"},
            )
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
            return web.Response(
                body=soap_ok(svc, action, f"<Source>{src}</Source><Sink></Sink>"),
                content_type="text/xml",
                charset="utf-8",
            )
        if action == "GetCurrentConnectionIDs":
            return web.Response(
                body=soap_ok(svc, action, "<ConnectionIDs>0</ConnectionIDs>"),
                content_type="text/xml",
                charset="utf-8",
            )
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

    async def _stream_local_file(
        self,
        local_path: Path,
        start: int,
        end: int,
        resp: web.StreamResponse,
    ) -> None:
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
                    sent = 0
                    async for chunk in upstream.content.iter_chunked(STREAM_WRITE_CHUNK):
                        await resp.write(chunk)
                        sent += len(chunk)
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
                    data = await self._fetch_chunk(session, ep, target_url, c_start, c_end)
                    chunk_data[idx] = data
            except BaseException as exc:
                chunk_errors[idx] = exc
            finally:
                chunk_events[idx].set()

        tasks = [
            asyncio.create_task(_worker(idx, chunks[idx][0], chunks[idx][1]))
            for idx in range(1, total_chunks)
        ]

        try:
            # Stream chunk 0 immediately as bytes arrive while chunks 1..N prefetch concurrently
            await self._stream_range_direct(session, ep, target_url, chunks[0][0], chunks[0][1], resp)
            async with window_cond:
                next_to_write = 1
                window_cond.notify_all()

            for idx in range(1, total_chunks):
                await chunk_events[idx].wait()
                if idx in chunk_errors:
                    raise chunk_errors[idx]
                data = chunk_data.pop(idx)
                await resp.write(data)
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
        app.router.add_route("GET", r"/pl/{pl_id:\d+}/ep/{idx:\d+}{ext:(?:\.[^/]+)?}", self.handle_episode)
        app.router.add_route("HEAD", r"/pl/{pl_id:\d+}/ep/{idx:\d+}{ext:(?:\.[^/]+)?}", self.handle_episode)
        app.router.add_route("GET", r"/ep/{idx:\d+}{ext:(?:\.[^/]+)?}", self.handle_episode)
        app.router.add_route("HEAD", r"/ep/{idx:\d+}{ext:(?:\.[^/]+)?}", self.handle_episode)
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


class PlaylistController:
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

    def proxy_url(self, ep: Episode) -> str:
        return f"{self.base_url}/pl/{self.pl_id}/ep/{ep.index}{ep.ext}"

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
        uri = self.proxy_url(ep)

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
        uri = self.proxy_url(ep)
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

            try:
                self.dlna.stop()
            except Exception:
                pass
            time.sleep(0.3)

            self.dlna.set_av_transport_uri(uri, ep.title, ep.mime_type, size=size)
            self.dlna.play()
            self._manual_stop = False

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

    def pause(self) -> None:
        self.dlna.pause()
        print("Paused.")

    def resume(self) -> None:
        self.dlna.play()
        print("Resumed.")

    def notify_cds_change(self) -> None:
        if self._loop and self._stop_fut and not self._stop_fut.done():
            self._loop.call_soon_threadsafe(
                lambda: asyncio.create_task(self.proxy_app.notify_all_cds_subs())
            )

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

    def get_subtitle(self) -> bool | None:
        if not self.device.rendering_control_url:
            return None
        root = self._soap(
            self.device.rendering_control_url,
            self.RC_SERVICE,
            "X_GetSubtitle",
            "<InstanceID>0</InstanceID>",
            timeout=10.0,
        )
        val = (root.findtext(".//CurrentSubtitle", default="") or "").strip().upper()
        if val == "ON":
            return True
        if val == "OFF":
            return False
        return None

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
            uri_m = re.search(r"(?:/pl/(\d+))?/ep/(\d+)(?:\.[a-z0-9]+)?$", pinfo["uri"])

            should_advance = False
            synced_idx: int | None = None
            cur_idx_snapshot = 0
            cur_pl_snapshot = 1
            prev_finished_ep: Episode | None = None
            prev_finished_dur = 0
            active_ep: Episode | None = None
            prog_rel = 0
            prog_dur = 0
            with self._lock:
                self._last_state_name = state
                uri_pl = int(uri_m.group(1)) if (uri_m and uri_m.group(1)) else self.pl_id
                if uri_m and uri_pl == self.pl_id and state in ("PLAYING", "LG_TRANSITIONING", "TRANSITIONING", "PAUSED_PLAYBACK", "PAUSED"):
                    tv_one_based = int(uri_m.group(2))
                    if 1 <= tv_one_based <= len(self.episodes) and tv_one_based - 1 != self.current_idx:
                        self.current_idx = tv_one_based - 1
                        self._has_played = True
                        self._pending_resume_sec = 0
                        self._seek_hold_target = None
                        if rel_sec > 0:
                            self._last_rel_sec = rel_sec
                        if dur_sec > 0:
                            self._last_dur_sec = dur_sec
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

                if state in ("PLAYING", "LG_TRANSITIONING", "PAUSED_PLAYBACK", "PAUSED") or (state == "TRANSITIONING" and rel_sec > 0):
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
                elif (
                    state in ("STOPPED", "NO_MEDIA_PRESENT")
                    and self._has_played
                    and self._seek_hold_target is None
                ):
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
            eff_buffering = (active_hold_snap is not None) or (pending_res_snap > 0) or (state in ("TRANSITIONING", "LG_TRANSITIONING", "BUFFERING"))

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


def select_device(tv_ip: str | None) -> DLNADevice:
    print("Scanning local network for DLNA TV renderers...")
    devices = discover_renderers(timeout=3.0, target_ip=tv_ip)
    if not devices and tv_ip:
        dev = fetch_device_info(f"http://{tv_ip}:1686/", tv_ip)
        if dev:
            devices = [dev]
    if not devices:
        hint = f" at {tv_ip}" if tv_ip else ""
        raise SystemExit(
            f"No DLNA MediaRenderer found{hint}. Ensure the TV is powered on and on the same network."
        )

    lg_devices = [d for d in devices if "LG" in d.friendly_name.upper() or "LG" in d.manufacturer.upper()]
    chosen = lg_devices[0] if lg_devices else devices[0]
    print(f"Found: {chosen.friendly_name} ({chosen.ip})")
    return chosen


def print_episodes(episodes: list[Episode], query: str = "", limit: int = 30) -> None:
    q = query.strip().lower()
    matches = [ep for ep in episodes if not q or q in ep.title.lower()]
    for ep in matches[:limit]:
        print(f"  {ep.index:3d}. {ep.title}")
    if len(matches) > limit:
        print(f"  ... ({len(matches) - limit} more; use 'list <keyword>' to filter)")


def interactive_loop(ctrl: PlaylistController | None, episodes: list[Episode]) -> None:
    if ctrl is None:
        print("\nMedia Server running. Browse it from your LG TV's Media Player app. Type 'quit' to exit.")
    else:
        print(
            "\nCommands: play <#> | next | prev | pause | resume | stop | "
            "seek <MM:SS> | sub <on|off> | status | list [filter] | quit"
        )
    while True:
        try:
            raw = input("lg-cast> ").strip()
        except (EOFError, KeyboardInterrupt):
            print()
            break
        if not raw:
            continue

        parts = raw.split(maxsplit=1)
        cmd = parts[0].lower()
        arg = parts[1].strip() if len(parts) > 1 else ""

        try:
            if cmd in ("quit", "q", "exit"):
                break
            elif cmd in ("list", "ls"):
                print_episodes(episodes, arg)
            elif ctrl is None:
                print("Running in --serve-only mode. Use 'list' or 'quit'.")
            elif cmd in ("help", "h", "?"):
                print(
                    "play <#> | next (n) | prev (p) | pause | resume (r) | stop | "
                    "seek <MM:SS> | sub <on|off> | status (s) | list [keyword] | quit (q)"
                )
            elif cmd == "play":
                if not arg.isdigit():
                    print("Usage: play <episode_number>")
                else:
                    ctrl.play_episode(int(arg))
            elif cmd in ("next", "n"):
                ctrl.next_episode()
            elif cmd in ("prev", "p"):
                ctrl.prev_episode()
            elif cmd == "pause":
                ctrl.pause()
            elif cmd in ("resume", "r"):
                ctrl.resume()
            elif cmd == "stop":
                ctrl.stop()
            elif cmd == "seek":
                hms = parse_seek_target(arg)
                if not hms:
                    print("Usage: seek <seconds | MM:SS | HH:MM:SS>")
                else:
                    ctrl.seek(hms)
            elif cmd == "sub":
                if arg.lower() in ("on", "off"):
                    ctrl.set_subtitle(arg.lower() == "on")
                else:
                    print("Usage: sub <on|off>")
            elif cmd in ("status", "s"):
                ctrl.print_status()
            else:
                print(f"Unknown command: {cmd}. Type 'help' for commands.")
        except Exception as exc:
            print(f"Error: {exc}")


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Push M3U episodes or a direct URL to an LG webOS TV via concurrent aiohttp DLNA proxy."
    )
    parser.add_argument(
        "target",
        help="Path to .m3u playlist, local video file, or http(s):// stream URL",
    )
    parser.add_argument("--title", default=None, help="Optional title when passing a direct URL or file")
    parser.add_argument("--start", type=int, default=1, help="1-based episode index to play first (default: 1)")
    parser.add_argument("--tv-ip", default=None, help="Optional LG TV IP address")
    parser.add_argument("--port", type=int, default=8765, help="Local HTTP server port (default: 8765)")
    parser.add_argument("--connections", type=int, default=6, help="Concurrent upstream Range connections (default: 6)")
    parser.add_argument("--chunk-mb", type=float, default=2.0, help="Chunk size in MB for concurrent download (default: 2.0)")
    parser.add_argument("--no-autoplay", action="store_true", help="Do not auto-advance or queue next episode")
    parser.add_argument(
        "--serve-only",
        action="store_true",
        help="Only run the DLNA Media Server (browse episodes from TV Media Player without pushing)",
    )
    parser.add_argument("--list", action="store_true", help="List playlist episodes and exit")
    args = parser.parse_args()

    meta_cache = UpstreamMetaCache()
    if args.target.lower().startswith(("http://", "https://")) or is_local_source(args.target) is not None:
        ep, info = build_single_url_episode(args.target, title_override=args.title)
        meta_cache.set_cached(ep.url, info)
        episodes = [ep]
        playlist_title = ep.title
        print(f"Prepared media: {ep.title} ({ep.mime_type})")
    else:
        episodes = parse_m3u(args.target)
        if not episodes:
            print("No playable entries found in playlist.", file=sys.stderr)
            return 1
        playlist_title = Path(args.target).stem
        print(f"Loaded {len(episodes)} episodes from {args.target}")

    if args.list:
        print_episodes(episodes, limit=len(episodes))
        return 0

    device = None if args.serve_only else select_device(args.tv_ip)
    lan_ip = get_lan_ip_for(device.ip if device else args.tv_ip)
    server_name = f"LG-Cast ({playlist_title})"

    dms = MediaServerConfig(
        server_name=server_name,
        playlist_title=playlist_title,
        episodes=episodes,
        base_url=f"http://{lan_ip}:{args.port}",
        meta_cache=meta_cache,
    )
    proxy_app = ConcurrentProxyApp(
        dms=dms,
        connections=args.connections,
        chunk_bytes=int(args.chunk_mb * 1024 * 1024),
    )
    srv_thread = AsyncServerThread(proxy_app, "0.0.0.0", args.port)
    actual_port = srv_thread.start()
    base_url = f"http://{lan_ip}:{actual_port}"
    dms.base_url = base_url
    print(
        f"aiohttp proxy ({args.connections} concurrent connections) & DLNA Media Server "
        f"at {base_url} (server name: '{server_name}')"
    )

    advertiser = SSDPAdvertiser(dms, lan_ip)
    advertiser.start()

    ctrl: PlaylistController | None = None
    if device is not None:
        dlna = DLNAClient(device)
        ctrl = PlaylistController(
            episodes=episodes,
            dlna=dlna,
            base_url=base_url,
            meta_cache=meta_cache,
            autoplay=not args.no_autoplay,
        )
        ctrl.start_monitor()

    try:
        if ctrl is not None:
            ctrl.play_episode(args.start)
        interactive_loop(ctrl, episodes)
    finally:
        if ctrl is not None:
            ctrl.shutdown()
            try:
                ctrl.stop()
            except Exception:
                pass
        advertiser.stop()
        srv_thread.stop()

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
