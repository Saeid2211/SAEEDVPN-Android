import json
import os

DEFAULTS = {
    "listen": "127.0.0.1",
    "port": 8787,
    "data_dir": "data",
    "public_dir": "public",
    "singbox": "sing-box",
    "curl": "curl",
    "admin_token": "",
    "api_keys": [],
    "interval_minutes": 20,
    "batch_size": 40,
    "parallel": 12,
    "base_port": 21000,
    # Publish exactly the ten best fresh candidates consumed by the Android client.
    "pool_size": 10,
    "max_candidates": 400,
    "per_host_limit": 2,
    "min_score": 50,
    "targets": [
        "https://cp.cloudflare.com/generate_204",
        "https://www.google.com/generate_204",
        "https://www.msftconnecttest.com/connecttest.txt",
    ],
    "country_url": "https://www.cloudflare.com/cdn-cgi/trace",
    "max_pool_age_hours": 3,
    "min_publish_checks": 6,
    "min_pool_servers": 10,
    "trusted_proxies": ["127.0.0.1", "::1"],
    "speed_url": "https://speed.cloudflare.com/__down?bytes=5000000",
    "upload_url": "https://speed.cloudflare.com/__up",
    "probe_count": 5,
    "probe_timeout": 8,
    "expire_fail_streak": 6,
    "expire_unseen_days": 3,
    "pool_valid_hours": 6,
    "rate_limit_per_min": 30,
    "repos": [
        "https://raw.githubusercontent.com/Pawdroid/Free-servers/main/sub",
        "https://raw.githubusercontent.com/mahdibland/ShadowsocksAggregator/master/Eternity.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-Config/refs/heads/main/All_Configs_Sub.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-Configs/main/Sub1.txt",
        "https://github.com/Epodonios/v2ray-configs/raw/main/All_Configs_Sub.txt",
        "https://github.com/Delta-Kronecker/V2ray-Config/raw/refs/heads/main/config/all_configs.txt",
        "https://raw.githubusercontent.com/Mahdi0024/ProxyCollector/master/sub/proxies.txt",
        "https://raw.githubusercontent.com/yebekhe/TelegramV2rayCollector/main/sub/normal/reality",
        "https://raw.githubusercontent.com/yebekhe/V2Hub/main/merged_base64",
        "https://raw.githubusercontent.com/soroushmirzaei/telegram-configs-collector/main/protocols/vless",
        "https://raw.githubusercontent.com/coldwater-10/V2ray-Configs/main/Sub1.txt",
        "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/sub/sub_merge.txt",
        "https://raw.githubusercontent.com/ALIILAPRO/v2rayNG-Config/main/sub.txt",
        "https://raw.githubusercontent.com/10ium/free-config/refs/heads/main/HighSpeed.txt",
        "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/refs/heads/main/BLACK_VLESS_RUS.txt",
    ],
    "extra_sources": [],
    # tamper (MITM) check: bytes fetched through a proxy must equal bytes fetched directly by the runner
    "canary_urls": [
        "https://cdn.jsdelivr.net/npm/jquery@3.7.1/dist/jquery.min.js",
        "https://cdnjs.cloudflare.com/ajax/libs/jquery/3.7.1/jquery.min.js",
    ],
    "tamper_ban_days": 7,
    "max_flaps": 6,                 # ok<->fail transitions among the last 24 checks before a server is considered unstable
    "vantage": "main",              # name of this test location
    "peers": [],                    # [{"name":..., "url": "https://host/path", "public_key": "<b64>"}]
    "quorum": 1,                    # how many vantages must see a server working (capped by how many tested it)
    "announce": {},                 # {"messages":[...], "flags":{...}, "app":{"latest":N,"min":N,"url":"","notes":""}}
    "extra_public_keys": [],        # key rotation: other keys the app should trust (signed by the current key)
}


def load(path=None):
    cfg = json.loads(json.dumps(DEFAULTS))
    if path and os.path.exists(path):
        with open(path, "r", encoding="utf-8") as f:
            cfg.update(json.load(f))
    env = os.environ.get("KALAN_ADMIN_TOKEN")
    if env:
        cfg["admin_token"] = env
    for k in ("data_dir", "public_dir"):
        os.makedirs(cfg[k], exist_ok=True)
    return cfg
