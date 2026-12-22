import json
import sqlite3
import threading
import time

SCHEMA = """
CREATE TABLE IF NOT EXISTS servers(
  id TEXT PRIMARY KEY, link TEXT, proto TEXT, host TEXT, port INTEGER, name TEXT,
  first_seen REAL, last_seen REAL, last_check REAL DEFAULT 0, last_ok REAL DEFAULT 0,
  fail_streak INTEGER DEFAULT 0, checks INTEGER DEFAULT 0, oks INTEGER DEFAULT 0,
  score REAL DEFAULT 0, ping INTEGER, jitter INTEGER, loss REAL, speed REAL, upload REAL, dest_ok INTEGER DEFAULT 0,
  country TEXT, tamper INTEGER DEFAULT 0, banned_until REAL DEFAULT 0, hist TEXT DEFAULT '');
CREATE TABLE IF NOT EXISTS history(server_id TEXT, ts REAL, ok INTEGER, ping INTEGER, speed REAL, score REAL);
CREATE INDEX IF NOT EXISTS h_ts ON history(ts);
CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v TEXT);
"""


class DB:
    def __init__(self, path):
        self.lock = threading.RLock()
        self.c = sqlite3.connect(path, check_same_thread=False)
        self.c.row_factory = sqlite3.Row
        self.c.executescript(SCHEMA)
        self._migrate()

    def close(self):
        """Close the SQLite handle deterministically (especially useful in tests and workers)."""
        with self.lock:
            if self.c is not None:
                self.c.close()
                self.c = None

    def _migrate(self):
        cols = {r["name"] for r in self.c.execute("PRAGMA table_info(servers)")}
        for name, ddl in (("country", "TEXT"), ("tamper", "INTEGER DEFAULT 0"),
                          ("banned_until", "REAL DEFAULT 0"), ("hist", "TEXT DEFAULT ''")):
            if name not in cols:
                self.c.execute("ALTER TABLE servers ADD COLUMN %s %s" % (name, ddl))
        self.c.commit()

    def q(self, sql, args=()):
        with self.lock:
            cur = self.c.execute(sql, args)
            self.c.commit()
            return cur.fetchall()

    def upsert_seen(self, parsed):
        now = time.time()
        with self.lock:
            for p in parsed:
                self.c.execute(
                    "INSERT INTO servers(id,link,proto,host,port,name,first_seen,last_seen) VALUES(?,?,?,?,?,?,?,?) "
                    "ON CONFLICT(id) DO UPDATE SET last_seen=excluded.last_seen",
                    (p["id"], p["link"], p["proto"], p["host"], p["port"], p["name"], now, now))
            self.c.commit()

    def pick_candidates(self, limit):
        """Never-checked first, then servers currently in the pool (keep them fresh), then oldest-checked."""
        rows = self.q("SELECT * FROM servers WHERE banned_until<? ORDER BY "
                      "CASE WHEN checks=0 THEN 0 WHEN score>0 THEN 1 ELSE 2 END, last_check ASC LIMIT ?", (time.time(), limit))
        return [dict(r) for r in rows]

    def record(self, sid, m, score, cfg=None):
        now = time.time()
        tampered = bool(m and m.get("tampered"))
        ok = 1 if (m and score > 0 and not tampered) else 0
        with self.lock:
            row = self.c.execute("SELECT hist FROM servers WHERE id=?", (sid,)).fetchone()
            hist = ((row["hist"] if row else "") + ("1" if ok else "0"))[-24:]
            if tampered:
                days = (cfg or {}).get("tamper_ban_days", 7)
                self.c.execute("UPDATE servers SET last_check=?, fail_streak=fail_streak+1, checks=checks+1, score=0, dest_ok=0, "
                               "tamper=1, banned_until=?, hist=? WHERE id=?", (now, now + days * 86400, hist, sid))
            elif ok:
                self.c.execute(
                    "UPDATE servers SET last_check=?, last_ok=?, fail_streak=0, checks=checks+1, oks=oks+1, score=?, ping=?, "
                    "jitter=?, loss=?, speed=?, upload=?, dest_ok=?, country=COALESCE(?, country), hist=? WHERE id=?",
                    (now, now, score, int(m.get("median_ms") or 0), int(m.get("jitter_ms") or 0), m.get("loss"),
                     m.get("speed_mbps"), m.get("upload_mbps"), 1 if m.get("dest_ok") else 0, m.get("country"), hist, sid))
            else:
                self.c.execute("UPDATE servers SET last_check=?, fail_streak=fail_streak+1, checks=checks+1, score=0, dest_ok=0, hist=? WHERE id=?",
                               (now, hist, sid))
            self.c.execute("INSERT INTO history VALUES(?,?,?,?,?,?)",
                           (sid, now, ok, int((m or {}).get("median_ms") or 0), (m or {}).get("speed_mbps"), score))
            self.c.commit()

    def expire(self, cfg):
        """Removes dead and vanished servers. Returns how many were deleted."""
        now = time.time()
        with self.lock:
            cur = self.c.execute(
                "DELETE FROM servers WHERE fail_streak>=? OR last_seen<?",
                (cfg["expire_fail_streak"], now - cfg["expire_unseen_days"] * 86400))
            n = cur.rowcount
            self.c.execute("DELETE FROM history WHERE ts<?", (now - 7 * 86400,))
            self.c.commit()
        return n

    @staticmethod
    def uptime(hist):
        return hist.count("1") / len(hist) if hist else 0.0

    @staticmethod
    def flaps(hist):
        return sum(1 for a, b in zip(hist, hist[1:]) if a != b)

    def top_pool(self, cfg, size=None):
        """Best servers: not banned, not tampered, not flapping; score is damped by recent uptime."""
        now = time.time()
        max_age = max(0.25, float(cfg.get("max_pool_age_hours", 3))) * 3600
        rows = self.q(
            "SELECT * FROM servers WHERE score>=? AND dest_ok=1 AND tamper=0 AND banned_until<? AND last_check>=?",
            (cfg["min_score"], now, now - max_age))
        cands = []
        for r in rows:
            d = dict(r)
            h = d.get("hist") or ""
            if len(h) >= 8 and self.flaps(h) >= cfg.get("max_flaps", 6):
                continue
            up = self.uptime(h) if h else 1.0
            d["uptime"] = round(up, 2)
            d["flaps"] = self.flaps(h)
            d["score"] = round(d["score"] * (0.6 + 0.4 * up), 1)
            cands.append(d)
        cands.sort(key=lambda d: d["score"], reverse=True)
        out, per_host = [], {}
        for d in cands:
            n = per_host.get(d["host"], 0)
            if n >= cfg["per_host_limit"]:
                continue
            per_host[d["host"]] = n + 1
            out.append(d)
            if len(out) >= (size or cfg["pool_size"]):
                break
        return out

    def next_seq(self):
        with self.lock:
            r = self.c.execute("SELECT v FROM meta WHERE k='seq'").fetchone()
            # Time-based so it stays monotonic even if the database is lost between CI runs
            # (the app rejects any pool whose seq is lower than the last one it accepted).
            n = max((int(r["v"]) if r else 0) + 1, int(time.time()))
            self.c.execute("INSERT INTO meta(k,v) VALUES('seq',?) ON CONFLICT(k) DO UPDATE SET v=excluded.v", (str(n),))
            self.c.commit()
            return n

    def set_meta(self, k, v):
        self.q("INSERT INTO meta(k,v) VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v", (k, json.dumps(v)))

    def get_meta(self, k, default=None):
        r = self.q("SELECT v FROM meta WHERE k=?", (k,))
        return json.loads(r[0]["v"]) if r else default

    def stats(self):
        r = self.q("SELECT COUNT(*) n, SUM(score>0) alive, SUM(checks=0) pending FROM servers")[0]
        return {"total": r["n"] or 0, "alive": r["alive"] or 0, "pending": r["pending"] or 0}
