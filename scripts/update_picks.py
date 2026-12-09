#!/usr/bin/env python3
"""Self-contained Moneycontrol Trade Spotlight scraper for MV Trade Spotlight."""

from __future__ import annotations

import datetime as dt
import html
import json
import os
import re
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any

ROOT_DIR = Path(__file__).resolve().parent.parent
ROOT_PICKS_PATH = ROOT_DIR / "picks.json"
ASSET_PICKS_PATH = ROOT_DIR / "app" / "src" / "main" / "assets" / "picks.json"

USER_AGENT = (
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)

DISCOVERY_URLS = [
    "https://www.moneycontrol.com/news/tags/trade-spotlight.html",
    "https://www.moneycontrol.com/rss/marketsnews.xml",
    "https://www.moneycontrol.com/news/business/markets/",
]

KNOWN_BROKERS = [
    "Axis Direct",
    "Teji Mandi",
    "Angel One",
    "Choice Broking",
    "Motilal Oswal",
    "HDFC Securities",
    "ICICI Direct",
    "ICICI Securities",
    "Kotak Securities",
    "Kotak Neo",
    "Anand Rathi",
    "Prabhudas Lilladher",
    "JM Financial Services",
    "JM Financial",
    "Mirae Asset ShareKhan",
    "Mirae Asset Sharekhan",
    "Sharekhan",
    "Religare Broking",
    "LKP Securities",
    "Nirmal Bang",
    "Bonanza Portfolio",
    "Bonanza",
    "Mehta Equities",
    "Samco Securities",
    "Samco",
    "Geojit Financial Services",
    "Geojit",
    "GEPL Capital",
    "Ventura Securities",
    "StoxBox",
    "SBI Securities",
    "Centrum Broking",
    "Renaissance",
    "Jainam Broking",
    "Jainam",
    "Waves Strategy Advisors",
    "Master Capital",
    "Mastertrust",
    "Ashika Stock Broking",
    "KRChoksey",
    "Bajaj Broking",
    "Indsec Securities",
    "Yes Securities",
    "Emkay Global",
    "Nuvama",
    "IIFL Securities",
    "IIFL Capital",
    "5paisa",
    "Asit C Mehta",
    "SMC Global Securities",
    "SMC Global",
    "Swastika Investmart",
    "Arihant Capital",
    "Systematix",
    "Hem Securities",
    "PhillipCapital",
    "IDBI Capital",
    "Reliance Securities",
    "Monarch Networth",
    "Chola Securities",
    "BP Equities",
    "HDFC Sky",
]

NON_BROKER_WORDS = {
    "moneycontrol", "nse", "bse", "nifty", "sensex", "bank nifty",
    "technical", "derivatives", "equity", "research", "market", "markets",
}

LOOKBACK_DAYS = 10


def fetch_text(url: str, timeout: int = 20) -> str | None:
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": USER_AGENT,
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language": "en-IN,en;q=0.9",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status >= 400:
                return None
            raw = resp.read()
            return raw.decode("utf-8", errors="replace")
    except (urllib.error.URLError, TimeoutError, OSError):
        return None


def discover_article_urls() -> list[str]:
    seen: list[str] = []
    seen_set: set[str] = set()
    link_re = re.compile(
        r"https?://www\.moneycontrol\.com/news/[a-z0-9\-/]*trade-spotlight[a-z0-9\-/]*\.html",
        re.IGNORECASE,
    )

    for source_url in DISCOVERY_URLS:
        body = fetch_text(source_url)
        if not body:
            continue

        # Parse RSS links if XML
        if source_url.endswith(".xml"):
            try:
                root = ET.fromstring(body)
                for item in root.findall(".//item"):
                    link = (item.findtext("link") or "").strip()
                    title = (item.findtext("title") or "").strip()
                    if (
                        "moneycontrol.com" in link
                        and ("trade-spotlight" in link.lower() or "trade spotlight" in title.lower())
                        and link not in seen_set
                    ):
                        seen_set.add(link)
                        seen.append(link)
            except ET.ParseError:
                pass

        for match in link_re.findall(body):
            clean = match.split("?")[0].strip()
            if clean not in seen_set:
                seen_set.add(clean)
                seen.append(clean)

    return seen[:14]


def strip_html(raw_html: str) -> str:
    cleaned = re.sub(r"<(script|style|noscript)[^>]*>.*?</\1>", " ", raw_html, flags=re.S | re.I)
    cleaned = re.sub(r"</(p|div|h[1-6]|li|tr|br)\s*>", "\n", cleaned, flags=re.I)
    cleaned = re.sub(r"<br\s*/?>", "\n", cleaned, flags=re.I)
    cleaned = re.sub(r"<[^>]+>", " ", cleaned)
    cleaned = html.unescape(cleaned)
    lines = [re.sub(r"\s+", " ", ln).strip() for ln in cleaned.splitlines()]
    return "\n".join(ln for ln in lines if ln)


def extract_title(raw_html: str) -> str:
    og = re.search(
        r'<meta[^>]+property=["\']og:title["\'][^>]+content=["\']([^"\']+)["\']',
        raw_html,
        re.I,
    )
    if og:
        return html.unescape(og.group(1)).strip()
    h1 = re.search(r"<h1[^>]*>(.*?)</h1>", raw_html, re.S | re.I)
    if h1:
        return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", h1.group(1)))).strip()
    return "Trade Spotlight"


def extract_date(raw_html: str) -> str:
    meta_patterns = [
        r'"datePublished"\s*:\s*"(\d{4}-\d{2}-\d{2})',
        r'<meta[^>]+property=["\']article:published_time["\'][^>]+content=["\'](\d{4}-\d{2}-\d{2})',
        r'<meta[^>]+name=["\']publish-date["\'][^>]+content=["\'](\d{4}-\d{2}-\d{2})',
    ]
    for pat in meta_patterns:
        m = re.search(pat, raw_html, re.I)
        if m:
            return m.group(1)
    return dt.datetime.now(dt.timezone.utc).date().isoformat()


def parse_number_list(text: str) -> list[float]:
    nums: list[float] = []
    for raw in re.findall(r"(?:Rs\.?|₹)?\s*(\d[\d,]*(?:\.\d+)?)", text, re.I):
        try:
            val = float(raw.replace(",", ""))
            if val > 0:
                nums.append(val)
        except ValueError:
            continue
    return nums


def detect_broker(block: str) -> str | None:
    lower = block.lower()
    for broker in KNOWN_BROKERS:
        if broker.lower() in lower:
            return broker
    patterns = [
        r"(?:Research|Analyst|Strategist|Head|Director|VP|President|Founder|Advisor)[^.\n]{0,40}?\b(?:at|with|of)\s+([A-Z][A-Za-z0-9 &.]{2,36})",
        r"(?:Recommended|Suggested|Picked|Shared|View)\s+(?:by|from)\s+([A-Z][A-Za-z0-9 &.]{2,36})",
        r"(?:Broker|Brokerage|Analyst|Research)\s*[:\-]\s*([A-Z][A-Za-z0-9 &.]{2,36})",
    ]
    for pat in patterns:
        m = re.search(pat, block)
        if m:
            raw = m.group(1).split("\n", 1)[0]
            raw = re.sub(
                r"\s+(?:has|have|recommends?|suggests?|expects?|sees?|maintains?|believes?|told|said|for|on|with|and|to)\b.*$",
                "",
                raw,
                flags=re.I,
            ).strip(" .,;:-'\"")
            if len(raw) >= 3 and raw.lower() not in NON_BROKER_WORDS:
                return raw
    return None


def detect_period(block: str) -> str | None:
    m = re.search(
        r"(?:Time\s*frame|Horizon|Period|Duration)\s*[:\-]\s*([A-Za-z0-9 \-]{3,32})",
        block,
        re.I,
    )
    if m:
        return m.group(1).strip(" .,;")
    for pat in [
        r"\b(\d+(?:\s*-\s*\d+)?\s+(?:trading\s+)?(?:sessions?|days?|weeks?|months?))\b",
        r"\b(Swing|Long-term|Short-term|Positional|Intraday|MOSt Overnight)\b",
    ]:
        m2 = re.search(pat, block, re.I)
        if m2:
            return m2.group(1).strip()
    return None


def find_preamble_start(text: str, prev_start: int, current_header_start: int) -> int:
    prev_block = text[prev_start:current_header_start]
    sl_matches = list(re.finditer(r"(?:Stop[\s\-]*Loss|SL)\s*[:\-]?\s*(?:of|at)?\s*(?:Rs\.?|₹)?\s*\d[\d,]*(?:\.\d+)?", prev_block, re.I))
    t_matches = list(re.finditer(r"(?:Targets?|Target\s*Price)\s*[:\-]\s*[^\n.;|]{1,80}", prev_block, re.I))
    last_end = max([m.end() for m in sl_matches + t_matches], default=-1)
    if last_end >= 0:
        nl = prev_block.find("\n", last_end)
        after_levels = prev_start + (nl + 1 if nl >= 0 else last_end)
    else:
        after_levels = max(prev_start, current_header_start - 500)
    return max(after_levels, current_header_start - 600)


def find_own_stock_scope_end(block: str) -> int:
    sl_m = re.search(r"(?:Stop[\s\-]*Loss|SL)\s*[:\-]?\s*(?:of|at)?\s*(?:Rs\.?|₹)?\s*\d[\d,]*(?:\.\d+)?", block, re.I)
    t_m = re.search(r"(?:Targets?|Target\s*Price)\s*[:\-]\s*[^\n.;|]{1,80}", block, re.I)
    last_end = max([m.end() for m in (sl_m, t_m) if m], default=-1)
    if last_end >= 0:
        nl = block.find("\n", last_end)
        after_line = nl + 1 if nl >= 0 else last_end
        if after_line >= len(block):
            return len(block)
        next_nl = block.find("\n", after_line)
        next_line_end = next_nl if next_nl >= 0 else len(block)
        next_line = block[after_line:next_line_end].strip()
        looks_like_next_intro = next_line.endswith(":") or bool(
            re.search(r"\b(recommends?|here are|top picks|stock picks|ideas|bets|meanwhile)\b", next_line, re.I)
        )
        if looks_like_next_intro:
            return after_line
        return min(next_line_end, after_line + 140)
    return min(len(block), 450)


def parse_article_picks(raw_html: str, url: str) -> list[dict[str, Any]]:
    title = extract_title(raw_html)
    date_str = extract_date(raw_html)
    text = strip_html(raw_html)

    # Match headings like "Federal Bank | CMP: Rs 373.5" or "Federal Bank (CMP: ₹373.5)"
    header_re = re.compile(
        r"^([A-Za-z][A-Za-z0-9&.\- ]{1,55}?)[ \t]*(?:\||\(|\-|:)[ \t]*CMP[ \t]*[:\-]?[ \t]*(?:Rs\.?|₹)?[ \t]*(\d[\d,]*(?:\.\d+)?)\)?",
        re.M | re.I,
    )
    matches = list(header_re.finditer(text))
    picks: list[dict[str, Any]] = []
    current_section_broker: str | None = None

    for idx, m in enumerate(matches):
        stock = re.sub(r"\s+", " ", m.group(1)).strip(" |:-")
        if len(stock) < 2 or len(stock) > 60:
            continue
        try:
            cmp_val = float(m.group(2).replace(",", ""))
        except ValueError:
            continue
        if cmp_val <= 0:
            continue

        leading_start = (
            max(0, m.start() - 900)
            if idx == 0
            else find_preamble_start(text, matches[idx - 1].end(), m.start())
        )
        leading_broker = detect_broker(text[leading_start : m.start()])
        if leading_broker:
            current_section_broker = leading_broker

        start = m.end()
        end = matches[idx + 1].start() if idx + 1 < len(matches) else min(len(text), start + 1800)
        block = text[start:end]

        # Extract call
        call = "BUY"
        call_match = re.search(
            r"(?:Strategy|Action|Call|Recommendation|View)\s*[:\-]\s*(Buy|Sell)\b|\b(Buy|Sell)\s+(?:call|rating|recommendation)\b",
            block,
            re.I,
        )
        if call_match:
            chosen = (call_match.group(1) or call_match.group(2) or "BUY").upper()
            call = "SELL" if chosen == "SELL" else "BUY"
        elif re.search(r"\bsell\b", block[:260], re.I) and not re.search(r"\bbuy\b", block[:260], re.I):
            call = "SELL"

        # Extract targets
        targets: list[float] = []
        t_match = re.search(
            r"(?:Targets?|Target\s*Price)\s*[:\-]\s*([^\n.;|]{1,80})",
            block,
            re.I,
        )
        if t_match:
            targets = parse_number_list(t_match.group(1))
        if not targets:
            t_prose = re.search(
                r"targets?\s+(?:of|at)?\s*(?:Rs\.?|₹)?\s*(\d[\d,]*(?:\.\d+)?)(?:\s*(?:,|/|and|-|to)\s*(?:Rs\.?|₹)?\s*(\d[\d,]*(?:\.\d+)?))?",
                block,
                re.I,
            )
            if t_prose:
                for g in t_prose.groups():
                    if g:
                        try:
                            targets.append(float(g.replace(",", "")))
                        except ValueError:
                            pass

        # Extract stop loss
        stop_loss: float | None = None
        sl_match = re.search(
            r"(?:Stop[\s\-]*Loss|SL)\s*[:\-]?\s*(?:of|at)?\s*(?:Rs\.?|₹)?\s*(\d[\d,]*(?:\.\d+)?)",
            block,
            re.I,
        )
        if sl_match:
            try:
                stop_loss = float(sl_match.group(1).replace(",", ""))
            except ValueError:
                stop_loss = None

        if not targets and stop_loss is None:
            continue

        own_end = find_own_stock_scope_end(block) if idx + 1 < len(matches) else len(block)
        own_block = block[:own_end]
        stock_broker = detect_broker(own_block)
        if stock_broker:
            current_section_broker = stock_broker
        else:
            stock_broker = current_section_broker

        picks.append(
            {
                "stock": stock,
                "cmp": cmp_val,
                "call": call,
                "targets": targets,
                "stop_loss": stop_loss,
                "period": detect_period(own_block),
                "broker": stock_broker,
                "date": date_str,
                "link": url,
                "title": title,
            }
        )

    return picks


def load_existing_picks() -> list[dict[str, Any]]:
    for path in (ROOT_PICKS_PATH, ASSET_PICKS_PATH):
        if path.exists():
            try:
                data = json.loads(path.read_text(encoding="utf-8"))
                picks = data.get("picks")
                if isinstance(picks, list):
                    return picks
            except Exception:
                pass
    return []


def main() -> int:
    urls = discover_article_urls()
    scraped_picks: list[dict[str, Any]] = []
    article_links_with_picks: set[str] = set()

    for url in urls:
        raw_html = fetch_text(url)
        if not raw_html:
            continue
        parsed = parse_article_picks(raw_html, url)
        if parsed:
            scraped_picks.extend(parsed)
            article_links_with_picks.add(url)

    today = dt.datetime.now(dt.timezone.utc).date()
    cutoff = today - dt.timedelta(days=LOOKBACK_DAYS)

    merged: dict[tuple[str, str, str], dict[str, Any]] = {}
    for pick in load_existing_picks() + scraped_picks:
        date_str = str(pick.get("date") or "")
        try:
            pick_date = dt.date.fromisoformat(date_str)
            if pick_date < cutoff:
                continue
        except ValueError:
            pass
        key = (
            str(pick.get("stock", "")).strip().lower(),
            str(pick.get("call", "")).strip().upper(),
            date_str,
        )
        if key[0]:
            merged[key] = pick

    sorted_picks = sorted(
        merged.values(),
        key=lambda p: (str(p.get("date", "")), str(p.get("stock", ""))),
        reverse=True,
    )

    if not sorted_picks:
        print("No picks available; keeping existing files unchanged.")
        return 0

    unique_articles = {str(p.get("link", "")) for p in sorted_picks if p.get("link")}
    payload = {
        "updated": dt.datetime.now(dt.timezone.utc).isoformat(),
        "days": LOOKBACK_DAYS,
        "articles": len(unique_articles),
        "picks": sorted_picks,
    }

    serialized = json.dumps(payload, indent=1, ensure_ascii=False) + "\n"
    ROOT_PICKS_PATH.write_text(serialized, encoding="utf-8")
    ASSET_PICKS_PATH.parent.mkdir(parents=True, exist_ok=True)
    ASSET_PICKS_PATH.write_text(serialized, encoding="utf-8")
    print(f"Updated picks.json with {len(sorted_picks)} picks from {len(unique_articles)} articles.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
