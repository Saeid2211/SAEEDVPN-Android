"""Pre-publish gate used by the CI workflow: refuses to deploy anything the app would reject."""
import json
import os
import time

from . import links, signing


def check(directory, pub_b64, min_servers=5, max_age_hours=3.0, min_score=50, now=None):
    msgs = []
    try:
        with open(os.path.join(directory, "pool.json"), "rb") as f:
            body = f.read()
        with open(os.path.join(directory, "pool.sig"), "r") as f:
            sig = f.read().strip()
    except OSError as e:
        return False, ["cannot read pool files: %s" % e]
    if not pub_b64:
        return False, ["no public key: app/.../backend.json has an empty publicKey"]
    if not signing.verify(pub_b64, body, sig):
        return False, ["signature does NOT verify with the public key in the app's backend.json "
                       "(wrong secret, or the app was not updated after generating a new key)"]
    try:
        doc = json.loads(body)
    except ValueError:
        return False, ["pool.json is not valid JSON"]
    now = time.time() if now is None else now
    gen, valid_until, seq = doc.get("generated", 0), doc.get("valid_until", 0), doc.get("seq", 0)
    if not isinstance(gen, (int, float)) or gen <= 0:
        msgs.append("generated timestamp is missing or invalid")
    elif gen > now + 600:
        msgs.append("pool generation time is more than 10 minutes in the future")
    elif now - gen > max_age_hours * 3600:
        msgs.append("pool is %.1f h old (limit %.1f h): this run produced nothing new" % ((now - gen) / 3600, max_age_hours))
    if not isinstance(valid_until, (int, float)) or valid_until <= now:
        msgs.append("pool already expired or valid_until is invalid")
    elif isinstance(gen, (int, float)) and valid_until - gen > 48 * 3600:
        msgs.append("pool validity window exceeds the app's 48-hour safety limit")
    if not isinstance(seq, int) or seq < 1_600_000_000:
        msgs.append("seq is not a monotonic timestamp: %r" % (seq,))
    servers = doc.get("servers", [])
    good = []
    for server in servers if isinstance(servers, list) else []:
        checked = server.get("checked", 0) if isinstance(server, dict) else 0
        link = server.get("link", "") if isinstance(server, dict) else ""
        score = server.get("score", 0) if isinstance(server, dict) else 0
        if (links.parse(link) and isinstance(checked, (int, float)) and checked > 0
                and isinstance(gen, (int, float)) and checked <= gen + 60
                and gen - checked <= max_age_hours * 3600
                and isinstance(score, (int, float)) and score >= min_score):
            good.append(server)
    if len(good) < min_servers:
        msgs.append("only %d usable servers (need %d)" % (len(good), min_servers))
    if msgs:
        return False, msgs
    return True, ["OK: %d servers, seq %d, %.0f min old" % (len(good), seq, (now - gen) / 60)]
