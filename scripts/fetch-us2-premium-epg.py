#!/usr/bin/env python3
"""Fetch epgshare US2 programmes for premium cable tvg-ids (MGM+, LMN, …).

Primary schedule source for DaddyLive movie nets when iptv-org `*.us` ids are
stub-only ("Live programming"). Writes a compact XMLTV extract the Android
gateway merges as gap-fill (`assets/epg_us2_premium/extract.xml.gz`).

Usage:
  python3 scripts/fetch-us2-premium-epg.py
  python3 scripts/fetch-us2-premium-epg.py --ids 'MGM+.HD.us2,LMN.HD.us2' --print-now
  python3 scripts/fetch-us2-premium-epg.py --no-write   # probe only
"""

from __future__ import annotations

import argparse
import gzip
import io
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from xml.sax.saxutils import escape

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "app" / "src" / "main" / "assets"
OUT_DIR = ASSETS / "epg_us2_premium"
OUT_XML_GZ = OUT_DIR / "extract.xml.gz"
OUT_META = OUT_DIR / "extract.meta.json"
US2_URL = "https://epgshare01.online/epgshare01/epg_ripper_US2.xml.gz"
UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/114.0.0.0 Safari/537.36"
)

# Playlist tvg-ids that must keep real US2 titles (not iptv-org stubs).
DEFAULT_IDS = (
    "MGM+.HD.us2",
    "LMN.HD.us2",
    "MGM+.Hits.HD.us2",
    "MGM+.Marquee.HD.us2",
    "MGM+.Drive-In.us2",
    "ReelzChannel.HD.us2",
    "Hallmark.Mystery.HD.us2",
    "Home.and.Garden.Television.HD.us2",
    "Turner.Classic.Movies.HD.us2",
    "Paramount+.with.Showtime.HD.us2",
    "Starz.Kids.HD.us2",
    "ION.Television.HD.us2",
    "Family.Entertainment.Television.us2",
    "Crime.and.Investigation.Network.HD.us2",
    "Smithsonian.HD.Network.us2",
    "Heroes.and.Icons.Network.SD.us2",
    "WE.tv.HD.us2",
)


def http_get(url: str, timeout: int = 120) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "*/*"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read()


def parse_xmltv_ts(raw: str) -> datetime | None:
    m = re.match(r"(\d{14})\s*([+-]\d{4})?", (raw or "").strip())
    if not m:
        return None
    base = datetime.strptime(m.group(1), "%Y%m%d%H%M%S")
    tz = m.group(2)
    if tz:
        sign = 1 if tz[0] == "+" else -1
        hours, mins = int(tz[1:3]), int(tz[3:5])
        from datetime import timedelta, timezone as tzmod

        offset = tzmod(sign * timedelta(hours=hours, minutes=mins))
        return base.replace(tzinfo=offset).astimezone(timezone.utc)
    return base.replace(tzinfo=timezone.utc)


def extract_blocks(xml_text: str, wanted: set[str]) -> tuple[dict[str, str], dict[str, list[str]]]:
    """Return channel blocks and programme blocks keyed by channel id."""
    channels: dict[str, str] = {}
    programmes: dict[str, list[str]] = {cid: [] for cid in wanted}
    for m in re.finditer(r"<channel\s[^>]*>.*?</channel>", xml_text, re.S):
        block = m.group(0)
        cid_m = re.search(r'id="([^"]+)"', block)
        if not cid_m:
            continue
        cid = cid_m.group(1)
        if cid in wanted:
            channels[cid] = block.strip()
    for m in re.finditer(r"<programme\s[^>]*>.*?</programme>", xml_text, re.S):
        block = m.group(0)
        cid_m = re.search(r'channel="([^"]+)"', block)
        if not cid_m:
            continue
        cid = cid_m.group(1)
        if cid in wanted:
            programmes[cid].append(block.strip())
    return channels, programmes


def now_title(programmes: list[str]) -> tuple[str, str, str] | None:
    now = datetime.now(timezone.utc)
    for block in programmes:
        start_m = re.search(r'start="([^"]+)"', block)
        stop_m = re.search(r'stop="([^"]+)"', block)
        title_m = re.search(r"<title[^>]*>([^<]*)</title>", block)
        if not (start_m and stop_m and title_m):
            continue
        start = parse_xmltv_ts(start_m.group(1))
        stop = parse_xmltv_ts(stop_m.group(1))
        if not start or not stop:
            continue
        if start <= now < stop:
            title = title_m.group(1).replace("&apos;", "'").replace("&amp;", "&")
            return title, start_m.group(1), stop_m.group(1)
    return None


def build_extract_xml(
    channels: dict[str, str],
    programmes: dict[str, list[str]],
    wanted: list[str],
) -> bytes:
    buf = io.StringIO()
    buf.write('<?xml version="1.0" encoding="UTF-8"?>\n')
    buf.write('<tv generator-info-name="StepDaddy US2 premium extract">\n')
    for cid in wanted:
        ch = channels.get(cid)
        if ch:
            buf.write(ch)
            buf.write("\n")
        else:
            buf.write(f'<channel id="{escape(cid)}"><display-name>{escape(cid)}</display-name></channel>\n')
        for prog in programmes.get(cid, []):
            buf.write(prog)
            buf.write("\n")
    buf.write("</tv>\n")
    return buf.getvalue().encode("utf-8")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--ids",
        default=",".join(DEFAULT_IDS),
        help="Comma-separated US2 channel ids to extract",
    )
    parser.add_argument(
        "--us2",
        default="",
        help="Local US2 .xml.gz path (skip download when set)",
    )
    parser.add_argument("--out", default=str(OUT_XML_GZ), help="Output extract.xml.gz")
    parser.add_argument("--no-write", action="store_true", help="Do not write assets")
    parser.add_argument("--print-now", action="store_true", help="Print NOW titles")
    args = parser.parse_args()

    wanted_list = [x.strip() for x in args.ids.split(",") if x.strip()]
    wanted = set(wanted_list)
    if not wanted:
        print("No channel ids requested", file=sys.stderr)
        return 2

    if args.us2:
        raw = Path(args.us2).read_bytes()
        source = args.us2
    else:
        print(f"Downloading {US2_URL} …", flush=True)
        raw = http_get(US2_URL)
        source = US2_URL

    if raw[:2] == b"\x1f\x8b":
        text = gzip.decompress(raw).decode("utf-8", errors="replace")
    else:
        text = raw.decode("utf-8", errors="replace")

    channels, programmes = extract_blocks(text, wanted)
    print(f"source={source} chars={len(text)}")
    for cid in wanted_list:
        n = len(programmes.get(cid, []))
        has_ch = cid in channels
        print(f"  {cid}: channel={'yes' if has_ch else 'NO'} programmes={n}")
        if args.print_now or True:
            now = now_title(programmes.get(cid, []))
            if now:
                title, start, stop = now
                print(f"    NOW: {title}  ({start} → {stop})")
            elif n:
                print("    NOW: (none in window)")
            else:
                print("    NOW: (no programmes)")

    missing = [cid for cid in wanted_list if not programmes.get(cid)]
    if missing:
        print(f"WARNING: no programmes for {missing}", file=sys.stderr)

    if args.no_write:
        return 0 if not missing else 1

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    xml_bytes = build_extract_xml(channels, programmes, wanted_list)
    with gzip.open(out_path, "wb", compresslevel=6) as gz:
        gz.write(xml_bytes)
    meta = {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "source": source,
        "channel_ids": wanted_list,
        "programme_counts": {cid: len(programmes.get(cid, [])) for cid in wanted_list},
        "bytes_xml": len(xml_bytes),
        "bytes_gz": out_path.stat().st_size,
    }
    meta_path = out_path.with_suffix("").with_suffix(".meta.json")
    if out_path.name.endswith(".xml.gz"):
        meta_path = out_path.parent / "extract.meta.json"
    meta_path.write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
    print(f"Wrote {out_path} ({out_path.stat().st_size} bytes) + {meta_path.name}")
    return 0 if not missing else 1


if __name__ == "__main__":
    raise SystemExit(main())
