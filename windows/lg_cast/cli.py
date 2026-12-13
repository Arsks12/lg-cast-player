"""Command-line interface for pushing M3U playlists or direct URLs to LG TVs."""

from __future__ import annotations

import argparse
from pathlib import Path
import sys

from .dlna import DLNAClient, discover_renderers, fetch_device_info
from .media_server import MediaServerConfig, SSDPAdvertiser
from .models import DLNADevice, Episode, get_lan_ip_for, is_local_source, parse_m3u, parse_seek_target
from .playback import PlaylistController
from .proxy import AsyncServerThread, ConcurrentProxyApp, UpstreamMetaCache, build_single_url_episode


def select_device(tv_ip: str | None) -> DLNADevice:
    """Discover and pick an LG DLNA MediaRenderer on the LAN."""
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
    """Print episode titles filtered by optional query."""
    q = query.strip().lower()
    matches = [ep for ep in episodes if not q or q in ep.title.lower()]
    for ep in matches[:limit]:
        print(f"  {ep.index:3d}. {ep.title}")
    if len(matches) > limit:
        print(f"  ... ({len(matches) - limit} more; use 'list <keyword>' to filter)")


def interactive_loop(ctrl: PlaylistController | None, episodes: list[Episode]) -> None:
    """Run an interactive REPL for controlling TV playback."""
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
    """CLI entrypoint."""
    parser = argparse.ArgumentParser(
        description="Push M3U episodes or a direct URL to an LG webOS TV via concurrent aiohttp DLNA proxy."
    )
    parser.add_argument("target", help="Path to .m3u playlist, local video file, or http(s):// stream URL")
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
