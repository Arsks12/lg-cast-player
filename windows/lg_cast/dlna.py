"""UPnP/DLNA SSDP renderer discovery and SOAP AVTransport / RenderingControl client."""

from __future__ import annotations

import re
import socket
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape as xml_escape

from .models import SSDP_ADDR, SSDP_PORT, DLNADevice, build_didl_item, wrap_didl


def discover_renderers(timeout: float = 3.0, target_ip: str | None = None) -> list[DLNADevice]:
    """Send SSDP M-SEARCH and return discovered DLNA MediaRenderer devices."""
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
    """Fetch and parse UPnP device description XML at location."""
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
    """Thread-safe SOAP client for UPnP AVTransport:1 and RenderingControl:1."""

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

    def stop(self) -> None:
        self._av("Stop", "<InstanceID>0</InstanceID>")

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
