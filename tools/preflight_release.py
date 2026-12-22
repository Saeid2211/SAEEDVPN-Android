#!/usr/bin/env python3
"""Refuse a public release while the Android app is not wired to a real signed pool."""
import base64
import json
import os
import subprocess
import sys
import tempfile
from urllib.parse import urlsplit

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BACKEND = os.path.join(ROOT, "app/src/main/assets/backend.json")
SERVERS = os.path.join(ROOT, "app/src/main/assets/servers.json")
NOTICE = os.path.join(ROOT, "app/src/main/assets/NOTICE.txt")

def fail(message):
    print("RELEASE BLOCKED: " + message, file=sys.stderr)
    raise SystemExit(2)

try:
    with open(BACKEND, encoding="utf-8") as f:
        cfg = json.load(f)
except Exception as exc:
    fail("cannot read backend.json: " + str(exc))
urls = cfg.get("backends")
if not isinstance(urls, list) or not urls:
    fail("backend.json must contain at least one HTTPS backend URL")
for url in urls:
    try:
        parsed = urlsplit(url)
        valid = (parsed.scheme.lower() == "https" and bool(parsed.hostname) and
                 parsed.username is None and parsed.password is None and
                 not parsed.query and not parsed.fragment and "REPLACE-" not in url)
    except Exception:
        valid = False
    if not valid:
        fail("backend URL must be a real HTTPS base URL without credentials, query, fragment or placeholder")
api_key = cfg.get("apiKey", "")
if not isinstance(api_key, str):
    fail("backend.json apiKey must be a string (leave it empty for a public signed pool)")
if api_key.strip():
    fail("public APK must not embed a shared API key; publish the signed public pool instead")
key_value = cfg.get("publicKey", "")
if not isinstance(key_value, str):
    fail("backend.json publicKey must be a Base64 string")
key = key_value.strip()
if not key:
    fail("backend.json publicKey is empty; configure the app with the backend's ECDSA P-256 public key")
source_value = cfg.get("sourceUrl", "")
if not isinstance(source_value, str):
    fail("backend.json sourceUrl must be a string")
source_url = source_value.strip()
try:
    source = urlsplit(source_url)
    source_ok = (source.scheme.lower() == "https" and bool(source.hostname) and
                 source.username is None and source.password is None and
                 not source.query and not source.fragment and "REPLACE-" not in source_url)
except Exception:
    source_ok = False
if not source_ok:
    fail("backend.json sourceUrl must point to the canonical public HTTPS source repository")
try:
    with open(NOTICE, encoding="utf-8") as f:
        notice = f.read()
except Exception as exc:
    fail("cannot read app NOTICE.txt: " + str(exc))
if source_url not in notice or "NOT_CONFIGURED" in notice:
    fail("app NOTICE.txt must include the exact configured corresponding-source URL")
for license_file in (os.path.join(ROOT, "COPYING"), os.path.join(ROOT, "LICENSE"),
                     os.path.join(ROOT, "LICENSES", "Apache-2.0.txt"),
                     os.path.join(ROOT, "THIRD_PARTY_NOTICES.md")):
    if not os.path.isfile(license_file) or os.path.getsize(license_file) < 100:
        fail("required license / third-party notice missing: " + os.path.relpath(license_file, ROOT))
extra_keys = cfg.get("publicKeys", [])
if not isinstance(extra_keys, list):
    fail("backend.json publicKeys must be a JSON list")
if any(not isinstance(k, str) for k in extra_keys):
    fail("every backend.json publicKeys entry must be a Base64 string")
keys = [key] + [k.strip() for k in extra_keys if k.strip()]
for index, candidate in enumerate(dict.fromkeys(keys)):
    try:
        der = base64.b64decode(candidate, validate=True)
    except Exception:
        fail("public key %d is not valid Base64" % (index + 1))
    with tempfile.NamedTemporaryFile() as tmp:
        tmp.write(der); tmp.flush()
        try:
            result = subprocess.run(["openssl", "pkey", "-pubin", "-inform", "DER", "-in", tmp.name, "-text", "-noout"],
                                    capture_output=True, text=True, check=True)
        except Exception:
            fail("public key %d is not a valid OpenSSL-readable public key" % (index + 1))
        if "prime256v1" not in result.stdout and "P-256" not in result.stdout:
            fail("public key %d must be an ECDSA P-256 key compatible with the app" % (index + 1))
try:
    with open(SERVERS, encoding="utf-8") as f:
        servers = json.load(f)
except Exception as exc:
    fail("cannot read servers.json: " + str(exc))
if not isinstance(servers, list) or any("PASTE_LINK_HERE" in str(x) for x in servers):
    fail("servers.json must be a JSON list without placeholder entries")
print("Release preflight passed: HTTPS backend, ECDSA P-256 public key, source URL, license notices, and server asset are configured.")
