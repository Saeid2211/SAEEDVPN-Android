"""Multi-vantage voting: other test locations publish signed reports; a server is trusted only if enough vantages see it work."""
import json
import time
import urllib.request
from urllib.parse import urlsplit

from . import signing


def _get(url, timeout=20, limit=3_000_000):
    if urlsplit(url).scheme.lower() != "https":
        raise ValueError("peer report must use HTTPS")
    req = urllib.request.Request(url, headers={"User-Agent": "SaeedVPNBackend"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        if urlsplit(r.geturl()).scheme.lower() != "https":
            raise ValueError("peer redirect downgraded from HTTPS")
        body = r.read(limit + 1)
        if len(body) > limit:
            raise ValueError("peer response exceeds size limit")
        return body


def fetch_report(peer, max_age_hours=6, log=print):
    base = peer["url"].rstrip("/")
    try:
        body, sig = _get(base + "/report.json"), _get(base + "/report.sig").decode().strip()
        if not signing.verify(peer["public_key"], body, sig):
            log("peer %s: bad signature, ignored" % peer.get("name"))
            return None
        doc = json.loads(body)
        if time.time() - doc.get("generated", 0) > max_age_hours * 3600:
            log("peer %s: report too old, ignored" % peer.get("name"))
            return None
        doc["vantage"] = peer.get("name") or doc.get("vantage", "peer")
        return doc
    except Exception as e:
        log("peer %s unreachable: %s" % (peer.get("name"), e))
        return None


def fetch_all(cfg, log=print):
    out = []
    for p in cfg.get("peers", []):
        r = fetch_report(p, log=log)
        if r:
            out.append(r)
    return out


def merge(rows, reports, quorum=1):
    """rows: pool candidates from the local vantage. Returns re-scored rows that enough vantages agree on."""
    out = []
    for r in rows:
        scores = [r["score"]]
        for rep in reports:
            e = rep.get("results", {}).get(r["id"])
            if e is not None:
                scores.append(float(e.get("score") or 0))
        positive = sum(1 for s in scores if s > 0)
        if positive < min(quorum, len(scores)):
            continue
        d = dict(r)
        d["score"] = round(sum(scores) / len(scores), 1)
        d["votes"] = positive
        d["vantages"] = len(scores)
        out.append(d)
    out.sort(key=lambda d: d["score"], reverse=True)
    return out
