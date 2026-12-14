"""UPnP MediaServer configuration (ContentDirectory Browse XML) and SSDP advertiser."""

from __future__ import annotations

from email.utils import formatdate
import re
import socket
import struct
import threading
from typing import TYPE_CHECKING
import uuid
from xml.sax.saxutils import escape as xml_escape

from .models import (
    SSDP_ADDR,
    SSDP_PORT,
    Episode,
    PlaylistGroup,
    build_didl_container,
    build_didl_item,
    named_proxy_url,
    wrap_didl,
)

if TYPE_CHECKING:
    from .proxy import UpstreamMetaCache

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


class MediaServerConfig:
    """UPnP MediaServer metadata and multi-playlist ContentDirectory Browse builder."""

    def __init__(
        self,
        server_name: str,
        playlist_title: str,
        episodes: list[Episode],
        base_url: str,
        meta_cache: "UpstreamMetaCache",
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
        return named_proxy_url(self.base_url, ep, pid)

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

    def stop(self) -> None:
        self._stop.set()
        for t in self._threads:
            t.join(timeout=1.5)
