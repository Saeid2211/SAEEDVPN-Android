#!/usr/bin/env python3
import os, shutil, sys, time
p = 'app/src/main/java/app/kalan/LinkParser.kt'
if not os.path.isfile(p):
    sys.exit('ERROR: run from project root (missing ' + p + ')')
s = open(p, encoding='utf-8').read()
repls = [
('''        val dnsTls = JSONObject()
            .put("enabled", true)
            .put("server_name", "cloudflare-dns.com")
        // SAEEDVPN_CELLULAR_DNS_V1: resolve proxy endpoints on the physical underlay; send app DoH through the selected VPN outbound.
        val dns = JSONObject().put("servers", JSONArray()
            .put(JSONObject().put("type", "https").put("tag", "remote")
                .put("server", "1.1.1.1").put("server_port", 443)
                .put("path", "/dns-query").put("tls", dnsTls).put("detour", fin))
            .put(JSONObject().put("type", "local").put("tag", "local")))
            .put("final", "remote").put("strategy", "prefer_ipv4")''',
'''        // SAEEDVPN_CELLULAR_DNS_FIX_V1: use the carrier DNS on the physical underlay.
        val dns = JSONObject().put("servers", JSONArray()
            .put(JSONObject().put("type", "local").put("tag", "local")))
            .put("final", "local").put("strategy", "ipv4_only")'''),
('.put("mtu", 1280)', '.put("mtu", 1200)'),
('''        val route = JSONObject().put("auto_detect_interface", true).put("final", fin).put("default_domain_resolver", "local")
            .put("rules", JSONArray().put(JSONObject().put("action", "sniff"))
                .put(JSONObject().put("protocol", "dns").put("action", "hijack-dns")))''',
'''        val route = JSONObject().put("auto_detect_interface", true).put("final", fin).put("default_domain_resolver", "local")
            .put("rules", JSONArray()
                .put(JSONObject().put("ip_version", 6).put("action", "reject"))
                .put(JSONObject().put("action", "sniff"))
                .put(JSONObject().put("protocol", "dns").put("action", "hijack-dns")))''')]
changed = False
for old, new in repls:
    if old in s:
        s = s.replace(old, new, 1)
        changed = True
    elif new in s:
        pass
    else:
        sys.exit('ERROR: pattern not found; project version differs')
if not changed:
    print('ALREADY_PATCHED')
    sys.exit(0)
bak = p + '.bak_cellular_tunnel_' + time.strftime('%Y%m%d_%H%M%S')
shutil.copy2(p, bak)
open(p, 'w', encoding='utf-8').write(s)
print('PATCHED ' + p)
print('BACKUP ' + bak)
