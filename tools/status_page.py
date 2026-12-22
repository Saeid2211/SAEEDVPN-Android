#!/usr/bin/env python3
"""Builds a small public status page (index.html + status.json) from the signed pool. No secrets, no external resources."""
import html
import json
import sys
import time
from collections import Counter

src, out = sys.argv[1], sys.argv[2]
doc = json.load(open(src + "/pool.json", encoding="utf-8"))
servers = doc.get("servers", [])
now = time.time()
status = {
    "generated": doc.get("generated"), "age_minutes": round((now - doc.get("generated", now)) / 60),
    "valid_until": doc.get("valid_until"), "seq": doc.get("seq"), "servers": len(servers),
    "vantages": doc.get("vantages", []),
    "by_country": dict(Counter((s.get("country") or "??") for s in servers)),
    "by_protocol": dict(Counter(s.get("proto") for s in servers)),
    "avg_score": round(sum(s.get("score", 0) for s in servers) / len(servers), 1) if servers else 0,
}
with open(out + "/status.json", "w", encoding="utf-8") as f:
    json.dump(status, f, indent=2)
rows = "".join("<tr><td>%s</td><td>%s</td></tr>" % (html.escape(str(k)), v) for k, v in sorted(status["by_country"].items()))
page = ("<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
        "<title>SAEED VPN status</title><style>body{font:15px system-ui;background:#0b1030;color:#eef;max-width:560px;margin:30px auto;padding:0 16px}"
        "td,th{padding:4px 12px;border-bottom:1px solid #334;text-align:left}</style>"
        "<h2>SAEED VPN pool status</h2><p>servers: <b>%d</b> &middot; average score: <b>%s</b> &middot; updated %d min ago &middot; vantages: %s</p>"
        "<table><tr><th>exit country<th>servers</tr>%s</table><p style='opacity:.6'>Signed data: pool.json + pool.sig</p>") % (
            status["servers"], status["avg_score"], status["age_minutes"], html.escape(", ".join(status["vantages"])), rows)
with open(out + "/index.html", "w", encoding="utf-8") as f:
    f.write(page)
print("status page written:", status["servers"], "servers")
