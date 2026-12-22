import json
import os
import time

from . import signing


def build_doc(cfg, db, pool, vantages=None):
    now = int(time.time())
    ann = cfg.get("announce") or {}
    doc = {
        "version": 2, "seq": db.next_seq(), "generated": now,
        "valid_until": now + int(cfg["pool_valid_hours"] * 3600),
        "vantages": vantages or [cfg.get("vantage", "main")],
        "servers": [{
            "id": s["id"], "link": s["link"], "name": s["name"], "proto": s["proto"], "country": s.get("country"),
            "ping": s["ping"], "jitter": s["jitter"], "loss": s["loss"], "speed": s["speed"], "upload": s["upload"],
            "score": s["score"], "uptime": s.get("uptime"), "flaps": s.get("flaps"), "checked": int(s["last_check"]),
        } for s in pool],
    }
    if cfg.get("extra_public_keys"):
        doc["keys"] = list(cfg["extra_public_keys"])     # key rotation list, authenticated by this document's signature
    if ann.get("messages"):
        doc["messages"] = list(ann["messages"])
    if ann.get("flags"):
        doc["flags"] = dict(ann["flags"])
    if ann.get("app"):
        doc["app"] = dict(ann["app"])
    return doc


def build_report(cfg, db):
    """This vantage's raw view of every recently tested server, for other aggregators to vote on."""
    rows = db.q("SELECT id,score,ping,country,last_check FROM servers WHERE last_check>?", (time.time() - 24 * 3600,))
    return {"version": 1, "vantage": cfg.get("vantage", "main"), "generated": int(time.time()),
            "results": {r["id"]: {"score": r["score"], "ping": r["ping"], "country": r["country"]} for r in rows}}


def _atomic(d, name, data):
    tmp = os.path.join(d, name + ".tmp")
    with open(tmp, "wb") as f:
        f.write(data)
    os.replace(tmp, os.path.join(d, name))


def write_report(cfg, report, priv):
    body = json.dumps(report, separators=(",", ":"), sort_keys=True, ensure_ascii=False).encode("utf-8")
    d = cfg["public_dir"]
    os.makedirs(d, exist_ok=True)
    _atomic(d, "report.json", body)
    _atomic(d, "report.sig", signing.sign(priv, body).encode())


def write(cfg, doc, priv):
    """Canonical bytes + detached signature, written atomically so servers/CDNs never see a half file."""
    body = json.dumps(doc, separators=(",", ":"), sort_keys=True, ensure_ascii=False).encode("utf-8")
    sig = signing.sign(priv, body)
    d = cfg["public_dir"]
    os.makedirs(d, exist_ok=True)
    for name, data in (("pool.json", body), ("pool.sig", sig.encode())):
        _atomic(d, name, data)
    return body, sig
