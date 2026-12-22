"""Quality score 0..100 from real measurements made through each proxy.

Weights are explicit and sum to 100:
availability 25, latency 15, jitter 10, download 25, upload 15,
protocol transport preference 10. A candidate must pass the hard reliability
gate before any weighted score is considered.
"""
from . import links


def score(m, proto="", link=""):
    if not m or m.get("ok_ratio", 0) < 0.6 or not m.get("dest_ok"):
        return 0.0

    ok_ratio = max(0.0, min(1.0, float(m.get("ok_ratio", 0.0))))
    median_ms = float(m.get("median_ms") or 1500.0)
    jitter_ms = float(m.get("jitter_ms") or 0.0)
    speed = m.get("speed_mbps")
    upload = m.get("upload_mbps")

    availability = ok_ratio * 25.0
    latency = max(0.0, min(1.0, 1.0 - (median_ms - 100.0) / 1400.0)) * 15.0
    jitter = max(0.0, min(1.0, 1.0 - jitter_ms / 300.0)) * 10.0
    download = max(0.0, min(float(speed or 0.0) / 25.0, 1.0)) * 25.0
    upload_score = max(0.0, min(float(upload or 0.0) / 10.0, 1.0)) * 15.0
    protocol = max(0.0, min(float(links.quality(proto, link)) / 5.0, 1.0)) * 10.0

    return round(min(100.0, availability + latency + jitter + download + upload_score + protocol), 1)
