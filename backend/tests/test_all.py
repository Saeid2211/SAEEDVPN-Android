import base64
import hashlib
import json
import os
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from kalan import collector, config, links, publish, scoring, server, signing, verifycmd  # noqa: E402
from kalan.checker import Checker  # noqa: E402
from kalan.db import DB  # noqa: E402
from kalan import worker  # noqa: E402

UUID = "11111111-2222-3333-4444-555555555555"
PBK = "A" * 43
REALITY = "vless://%s@example.com:443?type=tcp&security=reality&pbk=%s&sid=ab12&sni=www.microsoft.com&fp=chrome&flow=xtls-rprx-vision#r1" % (UUID, PBK)
VMESS = "vmess://" + base64.b64encode(json.dumps({"v": "2", "ps": "vm", "add": "vm.example.com", "port": "443", "id": UUID,
        "aid": "0", "net": "ws", "host": "cdn.example.com", "path": "/ws", "tls": "tls", "sni": "cdn.example.com"}).encode()).decode()
SS = "ss://" + base64.urlsafe_b64encode(b"aes-256-gcm:secret").decode().rstrip("=") + "@1.2.3.4:8388#ss1"
SS_LEGACY = "ss://" + base64.b64encode(b"chacha20-ietf-poly1305:pw@5.6.7.8:9000").decode() + "#legacy"
TROJAN = "trojan://pass123@t.example.com:443?type=ws&path=%2Ftr&host=h.example.com&sni=t.example.com#tj"


class Links(unittest.TestCase):
    def test_parse_all(self):
        for l, proto in ((REALITY, "VLESS"), (VMESS, "VMess"), (SS, "Shadowsocks"), (SS_LEGACY, "Shadowsocks"), (TROJAN, "Trojan")):
            p = links.parse(l)
            self.assertIsNotNone(p, l)
            self.assertEqual(p["proto"], proto)
            self.assertIsNotNone(links.outbound(l, "o0"), l)

    def test_details(self):
        ob = links.outbound(REALITY, "o0")
        self.assertEqual(ob["flow"], "xtls-rprx-vision")
        self.assertEqual(ob["tls"]["reality"]["public_key"], PBK)
        self.assertEqual(links.outbound(VMESS, "o1")["transport"]["type"], "ws")
        self.assertEqual(links.parse(SS_LEGACY)["host"], "5.6.7.8")
        self.assertEqual(links.outbound(TROJAN, "o2")["transport"]["headers"]["Host"], "h.example.com")

    def test_rejects_junk(self):
        bad = ["vless://not-a-uuid@a.com:443?security=tls#x",
               "vless://%s@a.com:443?security=reality&pbk=short&sid=zz#x" % UUID,
               "vless://%s@a.com:443?type=xhttp&security=tls#x" % UUID,
               "vless://%s@a.com:0?security=tls#x" % UUID,
               "ss://" + base64.b64encode(b"rc4-md5:pw").decode() + "@1.1.1.1:1#x",
               "vless://%s@a.com:443?security=tls&flow=xtls-rprx-vision&type=ws#x" % UUID,
               "garbage", ""]
        for l in bad:
            self.assertIsNone(links.outbound(l, "o"), l)

    def test_b64_variants(self):
        raw = "hello world??>>"
        for enc in (base64.b64encode, base64.urlsafe_b64encode):
            s = enc(raw.encode()).decode()
            self.assertEqual(links.b64(s), raw)
            self.assertEqual(links.b64(s.rstrip("=")), raw)


class Scoring(unittest.TestCase):
    def test_order(self):
        good = dict(ok_ratio=1.0, median_ms=200, jitter_ms=20, speed_mbps=12, upload_mbps=4, dest_ok=True)
        slow = dict(ok_ratio=1.0, median_ms=1200, jitter_ms=300, speed_mbps=0.5, upload_mbps=0.2, dest_ok=True)
        lossy = dict(ok_ratio=0.4, median_ms=200, jitter_ms=20, speed_mbps=12, dest_ok=True)
        nodest = dict(good, dest_ok=False)
        self.assertGreater(scoring.score(good), scoring.score(slow))
        self.assertEqual(scoring.score(lossy), 0.0)
        self.assertEqual(scoring.score(nodest), 0.0)
        self.assertEqual(scoring.score(None), 0.0)
        self.assertGreater(scoring.score(good, "VLESS", REALITY), scoring.score(good, "VMess", VMESS))

    def test_weighted_score_is_bounded_and_monotonic(self):
        baseline = dict(ok_ratio=0.8, median_ms=700, jitter_ms=120,
                        speed_mbps=5, upload_mbps=2, dest_ok=True)
        faster = dict(baseline, speed_mbps=20)
        better_upload = dict(baseline, upload_mbps=8)
        self.assertGreater(scoring.score(faster), scoring.score(baseline))
        self.assertGreater(scoring.score(better_upload), scoring.score(baseline))
        perfect = dict(ok_ratio=1.0, median_ms=100, jitter_ms=0,
                       speed_mbps=100, upload_mbps=100, dest_ok=True)
        self.assertEqual(scoring.score(perfect, "VLESS", REALITY), 100.0)

    def test_missing_throughput_never_receives_a_fake_bonus(self):
        no_speed = dict(ok_ratio=1.0, median_ms=100, jitter_ms=0, dest_ok=True)
        measured = dict(no_speed, speed_mbps=10, upload_mbps=5)
        self.assertGreater(scoring.score(measured), scoring.score(no_speed))


class Signing(unittest.TestCase):
    def test_roundtrip(self):
        with tempfile.TemporaryDirectory() as d:
            path, pub = signing.generate(d)
            self.assertEqual(oct(os.stat(path).st_mode & 0o777), "0o600")
            priv = signing.load_private(path)
            sig = signing.sign(priv, b"data")
            self.assertTrue(signing.verify(pub, b"data", sig))
            self.assertFalse(signing.verify(pub, b"datb", sig))
            self.assertFalse(signing.verify(pub, b"data", "AAAA"))


def mkcfg(d):
    c = config.load(None)
    c.update(data_dir=os.path.join(d, "data"), public_dir=os.path.join(d, "public"), port=0)
    os.makedirs(c["data_dir"], exist_ok=True)
    return c


class Database(unittest.TestCase):
    def test_lifecycle(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = mkcfg(d)
            db = DB(os.path.join(d, "t.db"))
            self.addCleanup(db.close)
            ps = [links.parse(l) for l in (REALITY, VMESS, SS, TROJAN)]
            db.upsert_seen(ps)
            self.assertEqual(db.stats()["pending"], 4)
            good = dict(ok_ratio=1, median_ms=200, jitter_ms=10, loss=0, speed_mbps=8, upload_mbps=2, dest_ok=True)
            db.record(ps[0]["id"], good, 90.0)
            for _ in range(cfg["expire_fail_streak"]):
                db.record(ps[1]["id"], None, 0.0)
            self.assertEqual(db.expire(cfg), 1)
            pool = db.top_pool(cfg)
            self.assertEqual([p["id"] for p in pool], [ps[0]["id"]])
            a, b = db.next_seq(), db.next_seq()
            self.assertGreater(a, 1_600_000_000)
            self.assertGreater(b, a)


    def test_top_pool_rejects_old_test_results(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = mkcfg(d)
            db = DB(os.path.join(d, "fresh.db"))
            self.addCleanup(db.close)
            p = links.parse(REALITY)
            db.upsert_seen([p])
            good = dict(ok_ratio=1, median_ms=90, jitter_ms=1, loss=0, speed_mbps=8, dest_ok=True)
            db.record(p["id"], good, 90.0)
            self.assertEqual(len(db.top_pool(cfg)), 1)
            db.q("UPDATE servers SET last_check=? WHERE id=?", (time.time() - 4 * 3600, p["id"]))
            self.assertEqual(db.top_pool(cfg), [])

    def test_per_host_limit(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = mkcfg(d)
            db = DB(os.path.join(d, "t.db"))
            self.addCleanup(db.close)
            ps = [links.parse("trojan://p%d@same.example.com:%d?sni=a#n%d" % (i, 1000 + i, i)) for i in range(5)]
            db.upsert_seen(ps)
            good = dict(ok_ratio=1, median_ms=100, jitter_ms=1, loss=0, speed_mbps=9, dest_ok=True)
            for p in ps:
                db.record(p["id"], good, 80.0)
            self.assertEqual(len(db.top_pool(cfg)), cfg["per_host_limit"])


class FakeChecker(Checker):
    """No sing-box/curl needed: only the orchestration, pruning, tamper and country logic is exercised."""
    TAMPER_PORT = None

    def _check_config(self, path):
        with open(path) as f:
            cfg = json.load(f)
        for i, ob in enumerate(cfg["outbounds"]):
            if ob.get("server") == "poison.example.com":
                return False, "decode config: outbounds[%d]: invalid" % i
        return True, ""

    def _start(self, path):
        class P:
            stderr = None
            def poll(self): return None
            def terminate(self): pass
            def wait(self, t=None): pass
            def kill(self): pass
        return P()

    def _wait_ports(self, proc, ports, timeout=15):
        pass

    def baseline(self):
        return {"https://canary.example/x": hashlib.sha256(b"clean").hexdigest()}

    def _curl(self, port, url, timeout, upload_file=None):
        return (port % 2 == 0), 0.3, 1_000_000.0

    def _fetch(self, port, url, timeout):
        if "cdn-cgi/trace" in url:
            return (port % 2 == 0), b"fl=1\nip=1.2.3.4\nloc=DE\n"
        if "canary" in url:
            return True, (b"EVIL" if port == self.TAMPER_PORT else b"clean")
        return (port % 2 == 0), b"x"


class CurlHttpStatus(unittest.TestCase):
    def test_http_error_body_is_not_a_successful_probe(self):
        from types import SimpleNamespace
        cfg = dict(config.DEFAULTS)
        checker = Checker(cfg, log=lambda *_: None)
        with mock.patch("kalan.checker.subprocess.run", return_value=SimpleNamespace(
                stdout="503 0.200 900000 0", returncode=0)):
            ok, elapsed, rate = checker._curl(22000, "https://example.test/", 3)
        self.assertFalse(ok)
        self.assertEqual(elapsed, 0.2)
        self.assertEqual(rate, 900000.0)

    def test_success_status_is_accepted(self):
        from types import SimpleNamespace
        cfg = dict(config.DEFAULTS)
        checker = Checker(cfg, log=lambda *_: None)
        with mock.patch("kalan.checker.subprocess.run", return_value=SimpleNamespace(
                stdout="204 0.050 0 0", returncode=0)):
            ok, _, _ = checker._curl(22000, "https://example.test/", 3)
        self.assertTrue(ok)


class CheckerTest(unittest.TestCase):
    def _items(self):
        poison = links.parse("trojan://pw@poison.example.com:443?sni=x#poison")
        return poison, [links.parse(l) for l in (REALITY, VMESS, SS, TROJAN)] + [poison]

    def test_batch_prunes_scores_and_country(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = mkcfg(d)
            cfg["base_port"] = 22000
            poison, items = self._items()
            res = FakeChecker(cfg).run_batch(items)
            self.assertNotIn(poison["id"], res)
            self.assertEqual(len(res), 4)
            good = [(m, sc) for m, sc in res.values() if sc > 0]
            self.assertTrue(good)
            self.assertTrue(all(m["country"] == "DE" and not m["tampered"] for m, _ in good))

    def test_tamper_detected_and_banned(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = mkcfg(d)
            cfg["base_port"] = 22000
            poison, items = self._items()
            FakeChecker.TAMPER_PORT = 22002
            try:
                res = FakeChecker(cfg).run_batch(items)
            finally:
                FakeChecker.TAMPER_PORT = None
            evil = items[2]                          # 3rd kept outbound -> port 22002
            m, sc = res[evil["id"]]
            self.assertTrue(m["tampered"])
            self.assertEqual(sc, 0.0)
            db = DB(os.path.join(d, "t.db"))
            self.addCleanup(db.close)
            db.upsert_seen(items[:4])
            db.record(evil["id"], m, sc, cfg)
            self.assertNotIn(evil["id"], [c["id"] for c in db.pick_candidates(50)])
            self.assertNotIn(evil["id"], [p["id"] for p in db.top_pool(cfg)])


class Reputation(unittest.TestCase):
    def test_flapping_and_uptime(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = mkcfg(d)
            db = DB(os.path.join(d, "t.db"))
            self.addCleanup(db.close)
            a = links.parse("trojan://a@a.example.com:443?sni=a#a")
            b = links.parse("trojan://b@b.example.com:443?sni=b#b")
            c = links.parse("trojan://c@c.example.com:443?sni=c#c")
            db.upsert_seen([a, b, c])
            good = dict(ok_ratio=1, median_ms=100, jitter_ms=1, loss=0, speed_mbps=9, dest_ok=True, country="US")
            for _ in range(12):
                db.record(a["id"], good, 90.0)                       # steady
            for i in range(12):
                db.record(b["id"], good if i % 2 == 0 else None, 90.0 if i % 2 == 0 else 0.0)   # flapping
            for i in range(12):
                db.record(c["id"], good if i % 4 else None, 90.0 if i % 4 else 0.0)             # mostly up, sometimes down
            db.record(c["id"], good, 90.0)
            pool = {p["id"]: p for p in db.top_pool(cfg)}
            self.assertIn(a["id"], pool)
            self.assertNotIn(b["id"], pool)                          # flapper excluded
            self.assertEqual(pool[a["id"]]["country"], "US")
            if c["id"] in pool:
                self.assertLess(pool[c["id"]]["score"], pool[a["id"]]["score"])   # lower uptime => damped score


class Peers(unittest.TestCase):
    def test_merge_quorum(self):
        from kalan import peers
        rows = [{"id": "x", "score": 90.0}, {"id": "y", "score": 80.0}, {"id": "z", "score": 70.0}]
        reports = [{"results": {"x": {"score": 80}, "y": {"score": 0}}}, {"results": {"x": {"score": 70}, "y": {"score": 0}}}]
        m = {r["id"]: r for r in peers.merge(rows, reports, quorum=2)}
        self.assertIn("x", m)
        self.assertNotIn("y", m)             # only the local vantage sees it work
        self.assertIn("z", m)                # nobody else tested it -> quorum is capped by who tested
        self.assertEqual(m["x"]["votes"], 3)
        self.assertAlmostEqual(m["x"]["score"], 80.0)

    def test_signed_report_roundtrip_and_forgery(self):
        from kalan import peers
        with tempfile.TemporaryDirectory() as d:
            cfg = mkcfg(d)
            cfg.update(api_keys=[])
            db = DB(os.path.join(d, "t.db"))
            self.addCleanup(db.close)
            p = links.parse(REALITY)
            db.upsert_seen([p])
            db.record(p["id"], dict(ok_ratio=1, median_ms=100, jitter_ms=1, loss=0, speed_mbps=9, dest_ok=True, country="NL"), 88.0)
            _, pub = signing.generate(os.path.join(d, "k"))
            priv = signing.load_private(os.path.join(d, "k", "private.pem"))
            publish.write_report(cfg, publish.build_report(cfg, db), priv)
            # Test signature and freshness handling without weakening the HTTPS-only peer transport.
            def local_report(url):
                name = url.rsplit("/", 1)[-1]
                with open(os.path.join(cfg["public_dir"], name), "rb") as f:
                    return f.read()
            url = "https://peer.example"
            with mock.patch("kalan.peers._get", side_effect=local_report):
                r = peers.fetch_report({"name": "peerA", "url": url, "public_key": pub}, log=lambda *_: None)
                self.assertEqual(r["vantage"], "peerA")
                self.assertEqual(r["results"][p["id"]]["country"], "NL")
                other = signing.generate(os.path.join(d, "k2"))[1]
                self.assertIsNone(peers.fetch_report({"name": "evil", "url": url, "public_key": other}, log=lambda *_: None))


class Announce(unittest.TestCase):
    def test_doc_fields(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = mkcfg(d)
            cfg["announce"] = {"messages": ["hello"], "flags": {"allow_untested": False}, "app": {"latest": 5, "min": 3, "url": "https://x"}}
            cfg["extra_public_keys"] = ["NEWKEY"]
            db = DB(os.path.join(d, "t.db"))
            self.addCleanup(db.close)
            doc = publish.build_doc(cfg, db, [], ["main", "peerA"])
            self.assertEqual(doc["keys"], ["NEWKEY"])
            self.assertEqual(doc["messages"], ["hello"])
            self.assertFalse(doc["flags"]["allow_untested"])
            self.assertEqual(doc["app"]["latest"], 5)
            self.assertEqual(doc["vantages"], ["main", "peerA"])


class Api(unittest.TestCase):
    def test_pool_signed_and_protected(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = mkcfg(d)
            cfg.update(api_keys=["appkey"], admin_token="adm")
            db = DB(os.path.join(d, "t.db"))
            self.addCleanup(db.close)
            p = links.parse(REALITY)
            db.upsert_seen([p])
            db.record(p["id"], dict(ok_ratio=1, median_ms=150, jitter_ms=5, loss=0, speed_mbps=9, upload_mbps=2, dest_ok=True), 91.0)
            _, pub = signing.generate(os.path.join(d, "k"))
            priv = signing.load_private(os.path.join(d, "k", "private.pem"))
            doc = publish.build_doc(cfg, db, db.top_pool(cfg))
            publish.write(cfg, doc, priv)
            srv = server.serve(cfg, db, {"seq": doc["seq"]})
            threading.Thread(target=srv.serve_forever, daemon=True).start()
            base = "http://127.0.0.1:%d" % srv.server_address[1]
            try:
                def get(path, headers=None):
                    return urllib.request.urlopen(urllib.request.Request(base + path, headers=headers or {}))
                with get("/v1/pool", {"X-Kalan-Key": "appkey"}) as r:
                    body, sig = r.read(), r.headers["X-Kalan-Signature"]
                    etag = r.headers["ETag"]
                self.assertTrue(signing.verify(pub, body, sig))
                self.assertFalse(signing.verify(pub, body + b" ", sig))
                j = json.loads(body)
                self.assertEqual(j["servers"][0]["link"], REALITY)
                self.assertGreater(j["valid_until"], j["generated"])
                with self.assertRaises(urllib.error.HTTPError) as c:
                    get("/v1/pool")
                self.assertEqual(c.exception.code, 401)
                with self.assertRaises(urllib.error.HTTPError) as c:
                    get("/v1/pool", {"X-Kalan-Key": "appkey", "If-None-Match": etag})
                self.assertEqual(c.exception.code, 304)
                self.assertEqual(json.load(get("/v1/health"))["total"], 1)
                with self.assertRaises(urllib.error.HTTPError) as c:
                    get("/admin")
                self.assertEqual(c.exception.code, 401)
                with self.assertRaises(urllib.error.HTTPError) as c:
                    get("/admin?token=adm")  # credentials in URLs are deliberately unsupported
                self.assertEqual(c.exception.code, 401)
                self.assertIn(b"SAEED VPN backend", get("/admin", {"Authorization": "Bearer adm"}).read())
            finally:
                srv.shutdown()
                srv.server_close()



class FetchTransportSafety(unittest.TestCase):
    class Response:
        def __init__(self, final_url, body=b"ok"):
            self.final_url, self.body = final_url, body
        def __enter__(self): return self
        def __exit__(self, *args): return False
        def geturl(self): return self.final_url
        def read(self, n=-1): return self.body[:n]

    def test_collector_rejects_plain_http_without_network(self):
        with mock.patch("kalan.collector.urllib.request.urlopen") as opened:
            with self.assertRaises(ValueError):
                collector._download("http://example.test/sub")
            opened.assert_not_called()

    def test_collector_rejects_https_downgrade(self):
        with mock.patch("kalan.collector.urllib.request.urlopen", return_value=self.Response("http://example.test/sub")):
            with self.assertRaisesRegex(ValueError, "downgraded"):
                collector._download("https://example.test/sub")

    def test_collector_rejects_oversized_response(self):
        with mock.patch("kalan.collector.urllib.request.urlopen", return_value=self.Response(
                "https://example.test/sub", b"x" * 9)):
            with self.assertRaisesRegex(ValueError, "size limit"):
                collector._download("https://example.test/sub", limit=8)

    def test_peer_reports_require_https(self):
        from kalan import peers
        with mock.patch("kalan.peers.urllib.request.urlopen") as opened:
            with self.assertRaises(ValueError):
                peers._get("http://peer.example/report.json")
            opened.assert_not_called()

    def test_peer_redirect_must_remain_https(self):
        from kalan import peers
        with mock.patch("kalan.peers.urllib.request.urlopen", return_value=self.Response("http://peer.example/report.json")):
            with self.assertRaisesRegex(ValueError, "downgraded"):
                peers._get("https://peer.example/report.json")



class MeasurementResilience(unittest.TestCase):
    def test_one_blocked_provider_does_not_fail_a_healthy_majority(self):
        class Probe(Checker):
            def _curl(self, port, url, timeout, upload_file=None):
                if "blocked.example" in url:
                    return False, 0.0, 0.0
                return True, 0.08, (1_000_000 if "__down" in url else 0)
            def _fetch(self, port, url, timeout):
                return True, b"loc=NL\n"
        cfg = dict(config.DEFAULTS)
        cfg.update(targets=["https://one.example/generate_204", "https://blocked.example/generate_204",
                           "https://three.example/connect"], country_url="https://country.example/trace",
                   probe_count=5, probe_timeout=2, speed_url="https://speed.example/__down",
                   upload_url="https://speed.example/__up", parallel=1)
        m = Probe(cfg, log=lambda *_: None)._measure(22000, None, {})
        self.assertTrue(m["dest_ok"])
        self.assertEqual(m["country"], "NL")
        self.assertGreaterEqual(m["ok_ratio"], 0.6)


class WorkerPublishSafety(unittest.TestCase):
    def test_failed_real_checks_do_not_refresh_old_signed_pool(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = mkcfg(d)
            cfg.update(batch_size=10, max_candidates=10, min_publish_checks=6, min_pool_servers=6)
            db = DB(os.path.join(d, "worker.db"))
            self.addCleanup(db.close)
            parsed = [links.parse(REALITY), links.parse(TROJAN)]
            old_body = b"previous-signed-pool"
            old_sig = b"previous-signature"
            os.makedirs(cfg["public_dir"], exist_ok=True)
            with open(os.path.join(cfg["public_dir"], "pool.json"), "wb") as f: f.write(old_body)
            with open(os.path.join(cfg["public_dir"], "pool.sig"), "wb") as f: f.write(old_sig)
            _, pub = signing.generate(os.path.join(d, "keys"))
            priv = signing.load_private(os.path.join(d, "keys", "private.pem"))
            class BrokenChecker:
                def run_batch(self, batch): raise RuntimeError("sing-box unavailable")
            status = {}
            with mock.patch.object(worker.collector, "fetch_all", return_value=parsed):
                worker.run_cycle(cfg, db, BrokenChecker(), priv, status, log=lambda *_: None)
            self.assertEqual(status.get("last_cycle_result"), "skipped_insufficient_real_checks")
            with open(os.path.join(cfg["public_dir"], "pool.json"), "rb") as f: self.assertEqual(f.read(), old_body)
            with open(os.path.join(cfg["public_dir"], "pool.sig"), "rb") as f: self.assertEqual(f.read(), old_sig)

class Verify(unittest.TestCase):
    def _pool(self, d, n=6, score=90.0, age=0):
        cfg = mkcfg(d)
        db = DB(os.path.join(d, "t.db"))
        self.addCleanup(db.close)
        ps = [links.parse("trojan://p%d@h%d.example.com:443?sni=a#n" % (i, i)) for i in range(n)]
        db.upsert_seen(ps)
        good = dict(ok_ratio=1, median_ms=100, jitter_ms=1, loss=0, speed_mbps=9, dest_ok=True)
        for p in ps:
            db.record(p["id"], good, score)
        _, pub = signing.generate(os.path.join(d, "k"))
        priv = signing.load_private(os.path.join(d, "k", "private.pem"))
        doc = publish.build_doc(cfg, db, db.top_pool(cfg))
        doc["generated"] -= age
        publish.write(cfg, doc, priv)
        return cfg, pub

    def test_ok_and_failures(self):
        with tempfile.TemporaryDirectory() as d:
            cfg, pub = self._pool(d)
            ok, m = verifycmd.check(cfg["public_dir"], pub)
            self.assertTrue(ok, m)
            ok, m = verifycmd.check(cfg["public_dir"], signing.generate(os.path.join(d, "other"))[1])
            self.assertFalse(ok)                                   # wrong key
            ok, m = verifycmd.check(cfg["public_dir"], pub, min_servers=50)
            self.assertFalse(ok)                                   # too few servers
            ok, m = verifycmd.check(cfg["public_dir"], "")
            self.assertFalse(ok)                                   # app has no key
            with open(os.path.join(cfg["public_dir"], "pool.json"), "ab") as f:
                f.write(b" ")
            ok, m = verifycmd.check(cfg["public_dir"], pub)
            self.assertFalse(ok)                                   # tampered body

    def test_stale(self):
        with tempfile.TemporaryDirectory() as d:
            cfg, pub = self._pool(d, age=5 * 3600)
            ok, m = verifycmd.check(cfg["public_dir"], pub, max_age_hours=3)
            self.assertFalse(ok, m)


class Collector(unittest.TestCase):
    def test_extract_and_mirrors(self):
        plain = "\n".join([REALITY, "junk", TROJAN])
        self.assertEqual(collector.extract(plain), [REALITY, TROJAN])
        self.assertEqual(collector.extract(base64.b64encode(plain.encode()).decode()), [REALITY, TROJAN])
        m = collector.mirrors("https://raw.githubusercontent.com/u/r/refs/heads/main/a/b.txt")
        self.assertEqual(m[1], "https://cdn.jsdelivr.net/gh/u/r@main/a/b.txt")
        m = collector.mirrors("https://github.com/u/r/raw/main/x.txt")
        self.assertEqual(m[1], "https://cdn.jsdelivr.net/gh/u/r@main/x.txt")


if __name__ == "__main__":
    unittest.main()
