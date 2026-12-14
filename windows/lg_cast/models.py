"""Domain models, constants, M3U parsing, DIDL-Lite XML builders, and time/range helpers."""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import re
import socket
import urllib.parse
import urllib.request
from xml.sax.saxutils import escape as xml_escape

USER_AGENT = "Mozilla/5.0"
DLNA_FLAGS = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
STREAM_WRITE_CHUNK = 64 * 1024
SSDP_ADDR = "239.255.255.250"
SSDP_PORT = 1900

MIME_BY_EXT: dict[str, str] = {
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


@dataclass(frozen=True)
class Episode:
    """Single playable item in a playlist."""

    index: int
    title: str
    url: str
    ext: str
    mime_type: str


@dataclass(frozen=True)
class PlaylistGroup:
    """Playlist exposed as a DLNA ContentDirectory container."""

    pl_id: int
    title: str
    episodes: list[Episode]


@dataclass(frozen=True)
class UpstreamInfo:
    """Resolved redirect URL, byte length, and range capability of a source."""

    final_url: str
    size: int | None
    accept_ranges: bool
    filename: str | None
    content_type: str | None


@dataclass(frozen=True)
class DLNADevice:
    """Discovered UPnP/DLNA MediaRenderer device."""

    ip: str
    friendly_name: str
    manufacturer: str
    location: str
    av_transport_url: str
    rendering_control_url: str | None


def is_local_source(source: str) -> Path | None:
    """Return local Path if source refers to an existing local file, else None."""
    if source.lower().startswith("file://"):
        parsed = urllib.parse.urlparse(source)
        p = Path(urllib.request.url2pathname(parsed.path))
        return p if p.is_file() else None
    if source.lower().startswith(("http://", "https://")):
        return None
    p = Path(source)
    return p if p.is_file() else None


def named_proxy_url(base_url: str, ep: Episode, pl_id: int) -> str:
    """Build a proxy stream URL ending with a URL-encoded episode filename."""
    raw = re.sub(r'[\\/:*?"<>|\r\n]+', " ", ep.title).strip() or f"Episode {ep.index}"
    fname = raw if raw.lower().endswith(ep.ext.lower()) else f"{raw}{ep.ext}"
    return f"{base_url}/pl/{pl_id}/ep/{ep.index}/{urllib.parse.quote(fname, safe='')}"


def detect_ext_and_mime(
    url: str,
    filename: str | None = None,
    content_type: str | None = None,
) -> tuple[str, str]:
    """Infer file extension and DLNA-compatible MIME type."""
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
    """Parse an M3U/M3U8 playlist file into a list of Episode objects."""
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
    """Write episodes to an M3U playlist file."""
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write("#EXTM3U\n")
        for ep in episodes:
            f.write(f"#EXTINF:-1,{ep.title}\n{ep.url}\n")


def get_lan_ip_for(target_ip: str | None) -> str:
    """Return local outbound IPv4 address used to reach target_ip."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect((target_ip or "8.8.8.8", 1900))
        return sock.getsockname()[0]
    finally:
        sock.close()


def parse_hms(hms: str | None) -> int:
    """Convert HH:MM:SS string to integer seconds."""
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
    """Format integer seconds as HH:MM:SS."""
    seconds = max(0, int(seconds))
    h, rem = divmod(seconds, 3600)
    m, s = divmod(rem, 60)
    return f"{h:02d}:{m:02d}:{s:02d}"


def parse_seek_target(text: str) -> str | None:
    """Parse seconds, MM:SS, or HH:MM:SS text into HH:MM:SS."""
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
    """Parse an HTTP Range header against total_size."""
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
    """Build a DIDL-Lite <item> XML snippet for a video resource."""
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
    """Build a DIDL-Lite <container> XML snippet."""
    return (
        f'<container id="{xml_escape(container_id)}" parentID="{xml_escape(parent_id)}" '
        f'restricted="1" searchable="0" childCount="{child_count}">'
        f"<dc:title>{xml_escape(title)}</dc:title>"
        "<upnp:class>object.container.storageFolder</upnp:class>"
        "</container>"
    )


def wrap_didl(inner_xml: str) -> str:
    """Wrap DIDL items/containers in a DIDL-Lite root element."""
    return (
        '<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" '
        'xmlns:dc="http://purl.org/dc/elements/1.1/" '
        'xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">'
        f"{inner_xml}"
        "</DIDL-Lite>"
    )
