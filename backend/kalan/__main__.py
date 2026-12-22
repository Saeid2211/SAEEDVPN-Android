import argparse
import json
import os
import sys
import threading

from . import config, signing


def main():
    ap = argparse.ArgumentParser(prog="kalan")
    ap.add_argument("cmd", choices=["run", "once", "keys", "pubkey", "verify"])
    ap.add_argument("--config", default="config.json")
    ap.add_argument("--key", default="data/keys/private.pem")
    ap.add_argument("--dir", default="public")
    ap.add_argument("--app-json", default="")
    ap.add_argument("--pub", default="")
    ap.add_argument("--min-servers", type=int, default=5)
    ap.add_argument("--max-age-hours", type=float, default=3.0)
    a = ap.parse_args()

    if a.cmd == "pubkey":
        print(signing.public_b64(signing.load_private(a.key)))
        return
    if a.cmd == "verify":
        from . import verifycmd
        pub = a.pub
        if not pub and a.app_json:
            with open(a.app_json, "r", encoding="utf-8") as f:
                pub = json.load(f).get("publicKey", "")
        ok, msgs = verifycmd.check(a.dir, pub, a.min_servers, a.max_age_hours)
        print("\n".join(msgs))
        sys.exit(0 if ok else 1)

    from . import server, worker
    from .checker import Checker
    from .db import DB
    cfg = config.load(a.config)
    keydir = os.path.join(cfg["data_dir"], "keys")
    if a.cmd == "keys":
        path, pub = signing.generate(keydir)
        print("private key:", path, "(keep it secret, never commit it)")
        print("public key (paste into the app's assets/backend.json):\n" + pub)
        return
    priv_path = os.path.join(keydir, "private.pem")
    if not os.path.exists(priv_path):
        raise SystemExit("No signing key. Run:  python -m kalan keys")
    priv = signing.load_private(priv_path)
    db = DB(os.path.join(cfg["data_dir"], "kalan.db"))
    status = {}
    if a.cmd == "once":
        worker.run_cycle(cfg, db, Checker(cfg), priv, status)
        return
    stop = threading.Event()
    threading.Thread(target=worker.loop, args=(cfg, db, priv, status, stop), daemon=True).start()
    srv = server.serve(cfg, db, status)
    print("listening on %s:%d" % (cfg["listen"], cfg["port"]))
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        stop.set()


main()
