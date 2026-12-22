import random
import threading
import time

from . import collector, peers, publish, signing
from .checker import Checker
from .db import DB


def run_cycle(cfg, db, checker, priv, status, log=print):
    parsed = collector.fetch_all(cfg, log)
    log("collected %d unique links" % len(parsed))
    if not parsed and db.stats()["total"] == 0:
        log("nothing collected and nothing known; keeping the last published pool")
        return
    db.upsert_seen(parsed)
    cands = db.pick_candidates(cfg["max_candidates"])
    random.shuffle(cands)
    cands.sort(key=lambda c: (c["checks"] != 0, c["score"] <= 0))   # unchecked first, then currently-good ones
    size = cfg["batch_size"]
    checked_count = 0
    for i in range(0, len(cands), size):
        batch = cands[i:i + size]
        try:
            res = checker.run_batch(batch)
        except Exception as e:
            log("batch failed: %s" % e)
            continue
        checked_count += len(res)
        for it in batch:
            m, sc = res.get(it["id"], (None, 0.0))
            db.record(it["id"], m, sc, cfg)
        log("checked %d/%d (real results: %d)" % (min(i + size, len(cands)), len(cands), checked_count))

    min_checks = max(1, int(cfg.get("min_publish_checks", 6)))
    if checked_count < min_checks:
        status["last_cycle"] = time.strftime("%Y-%m-%d %H:%M:%S")
        status["last_cycle_result"] = "skipped_insufficient_real_checks"
        status["real_checks"] = checked_count
        log("publish skipped: only %d real server results; minimum is %d; previous signed pool is preserved" %
            (checked_count, min_checks))
        db.expire(cfg)
        return

    removed = db.expire(cfg)
    reports = peers.fetch_all(cfg, log)
    pool = db.top_pool(cfg, cfg["pool_size"] * 3 if reports else None)
    names = [cfg.get("vantage", "main")] + [r["vantage"] for r in reports]
    if reports:
        pool = peers.merge(pool, reports, cfg.get("quorum", 1))[:cfg["pool_size"]]
    min_pool = max(1, int(cfg.get("min_pool_servers", 6)))
    if len(pool) < min_pool:
        status["last_cycle"] = time.strftime("%Y-%m-%d %H:%M:%S")
        status["last_cycle_result"] = "skipped_insufficient_fresh_servers"
        status["real_checks"] = checked_count
        status["pool_size"] = len(pool)
        log("publish skipped: only %d fresh qualified servers; minimum is %d; previous signed pool is preserved" %
            (len(pool), min_pool))
        return
    publish.write_report(cfg, publish.build_report(cfg, db), priv)
    doc = publish.build_doc(cfg, db, pool, names)
    publish.write(cfg, doc, priv)
    status["seq"] = doc["seq"]
    status["last_cycle"] = time.strftime("%Y-%m-%d %H:%M:%S")
    status["last_cycle_result"] = "published"
    status["real_checks"] = checked_count
    status["pool_size"] = len(pool)
    log("cycle done: pool=%d removed=%d stats=%s" % (len(pool), removed, db.stats()))


def loop(cfg, db, priv, status, stop, log=print):
    checker = Checker(cfg, log)
    while not stop.is_set():
        try:
            run_cycle(cfg, db, checker, priv, status, log)
        except Exception as e:
            log("cycle error: %s" % e)
        stop.wait(cfg["interval_minutes"] * 60)
