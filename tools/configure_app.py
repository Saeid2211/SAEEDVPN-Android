#!/usr/bin/env python3
"""Writes app/src/main/assets/backend.json so the app trusts YOUR signed pool and knows every mirror.

  python tools/configure_app.py --pages-url https://USER.github.io/REPO --github USER/REPO \\
         --public-key-file backend/data/keys/public.b64
(--github adds two more independent domains: jsDelivr and raw.githubusercontent.com, both serving the `mirror` branch.)
"""
import argparse
import json
import os
import sys
from urllib.parse import urlsplit

ap = argparse.ArgumentParser()
ap.add_argument("--pages-url", required=True)
ap.add_argument("--github", default="", help="OWNER/REPO: also add the jsDelivr and raw.githubusercontent.com mirrors")
ap.add_argument("--public-key", default="")
ap.add_argument("--public-key-file", default="")
ap.add_argument("--extra-key", action="append", default=[], help="additional trusted public key (key rotation), repeatable")
ap.add_argument("--extra-backend", action="append", default=[], help="additional mirror/API base URL (repeatable)")
ap.add_argument("--api-key", default="", help="not recommended for public APKs: an embedded API key is extractable")
ap.add_argument("--source-url", required=True, help="canonical HTTPS URL of the public source repository")
ap.add_argument("--out", default="app/src/main/assets/backend.json")
a = ap.parse_args()

key = a.public_key.strip()
if a.public_key_file:
    with open(a.public_key_file, "r") as f:
        key = f.read().strip()
if not key:
    sys.exit("public key missing (--public-key or --public-key-file)")
urls = [a.pages_url.rstrip("/")]
if a.github:
    if a.github.count("/") != 1:
        sys.exit("--github must look like OWNER/REPO")
    urls += ["https://cdn.jsdelivr.net/gh/%s@mirror" % a.github, "https://raw.githubusercontent.com/%s/mirror" % a.github]
urls += [u.rstrip("/") for u in a.extra_backend]
def validate_https_url(value, label):
    try:
        parsed = urlsplit(value)
        valid = (parsed.scheme.lower() == "https" and bool(parsed.hostname) and
                 parsed.username is None and parsed.password is None and
                 not parsed.query and not parsed.fragment and "REPLACE-" not in value)
    except Exception:
        valid = False
    if not valid:
        sys.exit(label + " must be a real HTTPS URL without credentials, query or fragment: " + value)

for u in urls:
    validate_https_url(u, "backend URL")
validate_https_url(a.source_url, "--source-url")
if a.api_key:
    sys.exit("Do not embed a shared API key in a public APK; clients can extract it. Publish a signed public pool or implement per-user authentication.")
keys = [key] + [k.strip() for k in a.extra_key if k.strip()]
# Validate every accepted key, not just the bootstrap key.
try:
    import base64
    import subprocess
    import tempfile
    for index, candidate in enumerate(keys):
        der = base64.b64decode(candidate, validate=True)
        with tempfile.NamedTemporaryFile() as tmp:
            tmp.write(der); tmp.flush()
            check = subprocess.run(["openssl", "pkey", "-pubin", "-inform", "DER", "-in", tmp.name, "-text", "-noout"],
                                   capture_output=True, text=True, check=True)
        if "prime256v1" not in check.stdout and "P-256" not in check.stdout:
            raise ValueError("key %d is not an EC P-256 public key" % (index + 1))
except Exception as exc:
    sys.exit("invalid ECDSA P-256 public key: " + str(exc))
os.makedirs(os.path.dirname(a.out), exist_ok=True)
with open(a.out, "w", encoding="utf-8") as f:
    json.dump({"backends": urls, "publicKey": keys[0], "publicKeys": keys, "apiKey": "", "sourceUrl": a.source_url}, f, indent=2)
    f.write("\n")
notice = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "app/src/main/assets/NOTICE.txt")
if os.path.abspath(a.out) == os.path.abspath(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "app/src/main/assets/backend.json")):
    with open(notice, "r", encoding="utf-8") as f:
        body = f.read()
    body = body.replace("Corresponding source repository: NOT_CONFIGURED — public release is blocked until tools/configure_app.py writes the canonical HTTPS URL here.",
                        "Corresponding source repository: " + a.source_url)
    with open(notice, "w", encoding="utf-8") as f:
        f.write(body)
print("wrote", a.out, "->", urls, "(%d key(s)); source repository configured" % len(keys))
