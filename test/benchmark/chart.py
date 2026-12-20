#!/usr/bin/env python3
"""Draws the README's throughput charts from the CSV that run_charts.py writes.

Usage: chart.py RESULTS.csv OUTPUT_DIR

Writes http1.svg, http2.svg and http3.svg (those the CSV has rows for) and
medians.md, a table of the medians, with each bar's p50 and p99 latency noted
beside its foot. A window with a failed request is left
out, and a server with no window left has no bar. Standard library only.
"""
import csv
import os
import statistics
import sys
from xml.sax.saxutils import escape

# Gumdrop is always the first bar, the rest keep the same order on every chart.
SERVERS = ["gumdrop", "netty", "jetty", "node", "spring", "fastapi", "laravel"]
PROTOCOLS = [("http1", "HTTP/1.1"), ("http2", "HTTP/2"), ("http3", "HTTP/3")]

WIDTH = 800
HEIGHT = 420
TOP = 80
BASELINE = 350
MARGIN = 24
GUMDROP = "#2a78d6"
OTHER = "#898781"
SURFACE = "#fcfcfb"
INK = "#0b0b0b"
INK_SECONDARY = "#52514e"
AXIS = "#c3c2b7"
FONT = "system-ui, -apple-system, 'Segoe UI', sans-serif"


def read_rows(path):
    with open(path, newline="") as f:
        return list(csv.DictReader(f))


def clean(row):
    return int(row["errors"]) == 0 and int(row["requests"]) > 0


def median(rows, column):
    values = [float(r[column]) for r in rows if r[column]]
    return statistics.median(values) if values else None


def summarise(rows, protocol):
    """One entry per server that has a window without failures, in bar order."""
    entries = []
    present = {r["server"] for r in rows if r["protocol"] == protocol}
    for server in sorted(present, key=lambda s: (SERVERS.index(s) if s in SERVERS else len(SERVERS), s)):
        mine = [r for r in rows if r["protocol"] == protocol and r["server"] == server]
        good = [r for r in mine if clean(r)]
        entry = {"server": server, "label": mine[0]["label"], "windows": len(good), "of": len(mine),
                 "connections": mine[0]["connections"], "concurrency": mine[0]["concurrency"],
                 "workers": mine[0]["workers"]}
        for column in ("rps", "p50_ms", "p99_ms", "server_cpu_us_per_req"):
            entry[column] = median(good, column)
        entries.append(entry)
    return entries


def wrap(label, width=15):
    lines = [""]
    for word in label.split():
        if lines[-1] and len(lines[-1]) + 1 + len(word) > width:
            lines.append(word)
        else:
            lines[-1] = (lines[-1] + " " + word).strip()
    return lines


def text(x, y, content, size=13, fill=INK, weight="normal", anchor="middle"):
    return ('<text x="%.1f" y="%.1f" font-size="%d" fill="%s" font-weight="%s" text-anchor="%s">%s</text>'
            % (x, y, size, fill, weight, anchor, escape(content)))


def bar(x, width, height, fill):
    """A bar with rounded top corners, standing on the baseline."""
    r = min(4.0, height, width / 2)
    top = BASELINE - height
    return ('<path d="M%.1f %d V%.1f Q%.1f %.1f %.1f %.1f H%.1f Q%.1f %.1f %.1f %.1f V%d Z" fill="%s"/>'
            % (x, BASELINE, top + r, x, top, x + r, top, x + width - r, x + width, top, x + width, top + r,
               BASELINE, fill))


def latencies(entry):
    """The percentiles noted beside a bar, those the CSV has."""
    return [(name, entry[name + "_ms"]) for name in ("p50", "p99") if entry[name + "_ms"] is not None]


def draw(name, entries):
    bars = [e for e in entries if e["rps"] is not None]
    if not bars:
        return None
    title = "%s: requests per second" % name
    first = bars[0]
    subtitle = ("13-byte GET over TLS, %s in flight on %s connections; median of %d windows; "
                "p50 and p99 beside each bar"
                % (first["concurrency"], first["connections"], max(e["of"] for e in bars)))
    description = "; ".join("%s %s requests per second%s"
                            % (e["label"], format(round(e["rps"]), ","),
                               "".join(", %s %.1f ms" % (name, value) for name, value in latencies(e)))
                            for e in bars)
    out = ['<svg xmlns="http://www.w3.org/2000/svg" width="%d" height="%d" viewBox="0 0 %d %d" role="img" '
           'font-family="%s">' % (WIDTH, HEIGHT, WIDTH, HEIGHT, FONT),
           "<title>%s</title>" % escape(title),
           "<desc>%s</desc>" % escape(description),
           '<rect width="%d" height="%d" fill="%s"/>' % (WIDTH, HEIGHT, SURFACE),
           text(MARGIN, 30, title, 18, INK, "600", "start"),
           text(MARGIN, 52, subtitle, 12, INK_SECONDARY, "normal", "start")]
    slot = (WIDTH - 2 * MARGIN) / len(bars)
    # narrow enough to leave room for the note between one bar and the next
    width = min(72.0, slot * 0.45)
    largest = max(e["rps"] for e in bars)
    for i, e in enumerate(bars):
        centre = MARGIN + slot * (i + 0.5)
        height = (BASELINE - TOP) * e["rps"] / largest
        out.append(bar(centre - width / 2, width, height, GUMDROP if e["server"] == "gumdrop" else OTHER))
        out.append(text(centre, BASELINE - height - 7, format(round(e["rps"]), ","), 13, INK, "600"))
        # at the foot, where it clears the value however short the bar
        notes = latencies(e)
        for line, (name, value) in enumerate(notes):
            foot = BASELINE - 6 - 28 * (len(notes) - 1 - line)
            for y, part in ((foot - 12, name), (foot, "%.1f ms" % value)):
                out.append(text(centre + width / 2 + 5, y, part, 10, INK_SECONDARY, "normal", "start"))
        for line, part in enumerate(wrap(e["label"])):
            out.append(text(centre, BASELINE + 19 + 15 * line, part, 12, INK_SECONDARY))
    out.append('<line x1="%d" y1="%.1f" x2="%d" y2="%.1f" stroke="%s"/>'
               % (MARGIN, BASELINE + 0.5, WIDTH - MARGIN, BASELINE + 0.5, AXIS))
    out.append("</svg>")
    return "\n".join(out) + "\n"


def number(value, pattern):
    return "-" if value is None else pattern.format(value)


def table(name, entries):
    lines = ["### " + name, "",
             "| Server | Req/s | p50 ms | p99 ms | CPU µs/request | Windows | Workers |",
             "|---|---:|---:|---:|---:|---:|---|"]
    for e in entries:
        lines.append("| %s | %s | %s | %s | %s | %d/%d | %s |"
                     % (e["label"], number(e["rps"], "{:,.0f}"), number(e["p50_ms"], "{:.2f}"),
                        number(e["p99_ms"], "{:.2f}"), number(e["server_cpu_us_per_req"], "{:.1f}"),
                        e["windows"], e["of"], e["workers"]))
    return "\n".join(lines) + "\n"


def main(argv):
    if len(argv) != 3:
        sys.exit(__doc__)
    rows = read_rows(argv[1])
    os.makedirs(argv[2], exist_ok=True)
    tables = []
    for protocol, name in PROTOCOLS:
        entries = summarise(rows, protocol)
        if not entries:
            continue
        tables.append(table(name, entries))
        svg = draw(name, entries)
        if svg:
            with open(os.path.join(argv[2], protocol + ".svg"), "w", encoding="utf-8") as f:
                f.write(svg)
    with open(os.path.join(argv[2], "medians.md"), "w", encoding="utf-8") as f:
        f.write("\n".join(tables))


if __name__ == "__main__":
    main(sys.argv)
