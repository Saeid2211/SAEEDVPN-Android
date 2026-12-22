"""REAL reachability checks: every candidate gets its own local mixed inbound inside ONE sing-box process,
and curl goes through it. This is what a TCP ping cannot tell you (the proxy may accept connections but pass nothing)."""
import hashlib
import json
import os
import re
import socket
import statistics
import subprocess
import tempfile
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor

from . import links, scoring


class Checker:
    def __init__(self, cfg, log=print):
        self.cfg = cfg
        self.log = log
        self._baseline = None
        self._baseline_at = 0.0

    # ---- hooks (replaced in tests) -------------------------------------------------------------
    def _curl(self, port, url, timeout, upload_file=None):
        """-> (ok, seconds, bytes_per_second). Goes through the proxy listening on 127.0.0.1:port."""
        args = [self.cfg["curl"], "-sS", "-o", "/dev/null", "-x", "socks5h://127.0.0.1:%d" % port,
                "--max-time", str(timeout), "-w", "%{http_code} %{time_total} %{speed_download} %{speed_upload}"]
        if upload_file:
            args += ["--data-binary", "@" + upload_file]
        try:
            r = subprocess.run(args + [url], capture_output=True, text=True, timeout=timeout + 5)
            code, t, down, up = r.stdout.strip().split()[:4]
            rate = float(up) if upload_file else float(down)
            # A positive transfer rate does not make an HTTP 4xx/5xx response healthy.
            # Reject error pages even when the server sent a body at a high speed.
            ok = 200 <= int(code) < 400
            return ok, float(t), rate
        except Exception:
            return False, 0.0, 0.0

    def _fetch(self, port, url, timeout):
        """-> (ok, body bytes) through the proxy. -f makes HTTP errors count as failures."""
        args = [self.cfg["curl"], "-sSf", "-x", "socks5h://127.0.0.1:%d" % port, "--max-time", str(timeout), "--max-filesize", "3000000", url]
        try:
            r = subprocess.run(args, capture_output=True, timeout=timeout + 5)
            return r.returncode == 0 and len(r.stdout) > 0, r.stdout
        except Exception:
            return False, b""

    def _download_direct(self, url):
        req = urllib.request.Request(url, headers={"User-Agent": "SaeedVPNBackend"})
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.read(3_000_000)

    def baseline(self):
        """Hashes of the canary files as seen DIRECTLY from the runner. A proxy that alters them is tampering."""
        if self._baseline is not None and time.time() - self._baseline_at < 3600:
            return self._baseline
        out = {}
        for url in self.cfg.get("canary_urls", []):
            try:
                out[url] = hashlib.sha256(self._download_direct(url)).hexdigest()
            except Exception as e:
                self.log("canary baseline failed for %s: %s" % (url, e))
        self._baseline, self._baseline_at = out, time.time()
        return out

    def _start(self, path):
        return subprocess.Popen([self.cfg["singbox"], "run", "-c", path], stdout=subprocess.DEVNULL,
                                stderr=subprocess.PIPE, start_new_session=True)

    def _check_config(self, path):
        r = subprocess.run([self.cfg["singbox"], "check", "-c", path], capture_output=True, text=True)
        return r.returncode == 0, (r.stderr or "") + (r.stdout or "")

    # ---- config -----------------------------------------------------------------------------
    def _build(self, items):
        base = self.cfg["base_port"]
        obs, ins, rules, kept = [], [], [], []
        for it in items:
            i = len(kept)
            ob = links.outbound(it["link"], "o%d" % i)
            if ob is None:
                continue
            kept.append((it, base + i))
            obs.append(ob)
            ins.append({"type": "mixed", "tag": "in%d" % i, "listen": "127.0.0.1", "listen_port": base + i})
            rules.append({"inbound": ["in%d" % i], "action": "route", "outbound": "o%d" % i})
        cfg = {"log": {"level": "error"}, "dns": {"servers": [{"type": "local", "tag": "local"}]},
               "inbounds": ins, "outbounds": obs + [{"type": "direct", "tag": "direct"}],
               "route": {"rules": rules, "final": "direct", "default_domain_resolver": "local"}}
        return cfg, kept

    @staticmethod
    def _trace_country(body):
        m = re.search(rb"^loc=([A-Z]{2})$", body, re.M)
        return m.group(1).decode() if m else None

    def _measure(self, port, upload_file, baseline=None):
        c = self.cfg
        targets = list(c.get("targets") or [])
        if not targets:
            targets = ["https://cp.cloudflare.com/generate_204"]
        times, ok_n = [], 0
        # Rotate endpoints across attempts so one blocked provider cannot dominate the result.
        for i in range(c["probe_count"]):
            url = targets[i % len(targets)]
            ok, t, _ = self._curl(port, url, c["probe_timeout"])
            if ok:
                ok_n += 1
                times.append(t * 1000.0)
        ratio = ok_n / float(c["probe_count"])
        m = {"ok_ratio": ratio, "loss": round(1 - ratio, 3),
             "median_ms": statistics.median(times) if times else None,
             "jitter_ms": statistics.pstdev(times) if len(times) > 1 else 0.0,
             "speed_mbps": None, "upload_mbps": None, "dest_ok": False,
             "tampered": False, "country": None}
        if ratio >= 0.6:
            # A majority of independent connectivity destinations is sufficient. Do not reject
            # an otherwise usable proxy solely because one CDN or endpoint is filtered.
            endpoint_results = []
            for url in targets:
                ok, _, _ = self._curl(port, url, c["probe_timeout"])
                endpoint_results.append(bool(ok))
            need = max(1, (len(targets) * 2 + 2) // 3)
            m["dest_ok"] = sum(endpoint_results) >= need
            country_url = c.get("country_url")
            if country_url:
                ok, body = self._fetch(port, country_url, c["probe_timeout"])
                if ok:
                    m["country"] = self._trace_country(body)
            if m["dest_ok"]:
                for url, h in (baseline or {}).items():
                    ok, body = self._fetch(port, url, c["probe_timeout"] + 8)
                    if ok and hashlib.sha256(body).hexdigest() != h:
                        m["tampered"] = True
                        break
                ok, _, rate = self._curl(port, c["speed_url"], 12)
                if ok and rate > 0 and not m["tampered"]:
                    m["speed_mbps"] = rate * 8 / 1e6
                if upload_file:
                    ok, _, rate = self._curl(port, c["upload_url"], 10, upload_file)
                    if ok and rate > 0:
                        m["upload_mbps"] = rate * 8 / 1e6
        return m

    def _wait_ports(self, proc, ports, timeout=15):
        end = time.time() + timeout
        while time.time() < end:
            if proc.poll() is not None:
                raise RuntimeError("sing-box exited: " + (proc.stderr.read().decode("utf-8", "replace")[:500] if proc.stderr else ""))
            try:
                socket.create_connection(("127.0.0.1", ports[-1]), 0.5).close()
                return
            except OSError:
                time.sleep(0.3)
        raise RuntimeError("sing-box did not open its ports")

    # ---- public ------------------------------------------------------------------------------
    def run_batch(self, items):
        """items: list of server dicts (with 'link','id','proto'). Returns {id: (metrics, score)}; untestable ones are absent."""
        bad = set()
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "c.json")
            for _ in range(25):
                cfg, kept = self._build([i for i in items if i["id"] not in bad])
                if not kept:
                    return {}
                with open(path, "w") as f:
                    json.dump(cfg, f)
                ok, msg = self._check_config(path)
                if ok:
                    break
                m = re.search(r"outbounds?\[(?:o)?(\d+)\]", msg)
                if not m or int(m.group(1)) >= len(kept):
                    raise RuntimeError("sing-box rejected config: " + msg[:300])
                bad.add(kept[int(m.group(1))][0]["id"])
            else:
                raise RuntimeError("too many invalid servers in batch")
            upload_file = os.path.join(td, "up.bin")
            with open(upload_file, "wb") as f:
                f.write(b"\0" * 1_500_000)
            proc = self._start(path)
            try:
                self._wait_ports(proc, [p for _, p in kept])
                with ThreadPoolExecutor(max_workers=self.cfg["parallel"]) as ex:
                    base = self.baseline()
                    futs = {it["id"]: (it, ex.submit(self._measure, port, upload_file, base)) for it, port in kept}
                    out = {}
                    for sid, (it, fut) in futs.items():
                        m = fut.result()
                        out[sid] = (m, 0.0 if m.get("tampered") else scoring.score(m, it["proto"], it["link"]))
                return out
            finally:
                proc.terminate()
                try:
                    proc.wait(5)
                except Exception:
                    proc.kill()
