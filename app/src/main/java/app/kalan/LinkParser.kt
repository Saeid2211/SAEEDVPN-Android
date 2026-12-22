package app.kalan

import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Parses share links (vless, vmess, trojan, ss, hysteria2) and WireGuard .conf text. */
object LinkParser {
    /** Collision-resistant, country-independent identity for a raw endpoint configuration. */
    private fun stableId(raw: String): String = MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(Charsets.UTF_8)).take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** Decodes standard or URL-safe base64, with or without padding. */
    fun b64(s: String): String {
        val t = s.filter { !it.isWhitespace() }.replace('-', '+').replace('_', '/')
        return String(Base64.decode(t + "=".repeat((4 - t.length % 4) % 4), Base64.DEFAULT))
    }

    fun parse(country: String, raw: String, nameOverride: String? = null): Server? { return try {
        val r = raw.trim()
        val id = stableId(r)
        val srv = when {
            r.startsWith("[Interface]") -> {
                val m = Regex("(?im)^\\s*Endpoint\\s*=\\s*\\[?([^\\]\\s]+?)\\]?:(\\d+)\\s*$").find(r)!!
                Server(id, country, nameOverride ?: "WireGuard", "WireGuard", r, m.groupValues[1], m.groupValues[2].toInt())
            }
            r.startsWith("vmess://") -> {
                val j = JSONObject(b64(r.removePrefix("vmess://")))
                Server(id, country, nameOverride ?: j.optString("ps", "VMess"), "VMess", r, j.getString("add"), j.get("port").toString().toInt())
            }
            r.startsWith("ss://") -> {
                val u = Uri.parse(r)
                val name = nameOverride ?: u.fragment ?: "Shadowsocks"
                if (u.host != null) Server(id, country, name, "Shadowsocks", r, u.host!!, u.port)
                else {
                    val body = b64(r.removePrefix("ss://").substringBefore('#')).substringAfterLast('@')
                    Server(id, country, name, "Shadowsocks", r, body.substringBeforeLast(':'), body.substringAfterLast(':').toInt())
                }
            }
            else -> {
                val u = Uri.parse(r)
                val proto = when (u.scheme) {
                    "vless" -> "VLESS"; "trojan" -> "Trojan"; "hysteria2", "hy2" -> "Hysteria2"; else -> return null
                }
                Server(id, country, nameOverride ?: u.fragment ?: proto, proto, r, u.host!!, (if (u.port == -1) 443 else u.port))
            }
        }
        if (srv.port in 1..65535 && srv.host.isNotBlank()) srv.copy(host = srv.host.trim('[', ']')) else null
    } catch (e: Exception) { null } }
}

class Built(val json: String, val used: List<Server>)

/** Builds a sing-box config with hot/standby urltests and encrypted direct DoH bootstrap to avoid selector DNS recursion. */
object SingBoxConfig {
    private fun b64(s: String): String = LinkParser.b64(s)

    // The core rejects the WHOLE config if one outbound is malformed, so junk public links are filtered here.
    private val UUID_RE = Regex("^[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}$")
    private val REALITY_KEY = Regex("^[A-Za-z0-9_-]{43}$")
    private val SHORT_ID = Regex("^([0-9a-fA-F]{2}){0,8}$")
    private val FPS = setOf("chrome", "firefox", "edge", "safari", "360", "qq", "ios", "android", "random", "randomized")
    private val SS_METHODS = setOf("aes-128-gcm", "aes-192-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305")
    private val VMESS_SEC = setOf("auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305")

    private fun tlsOf(sni: String, insecure: Boolean, fp: String?, alpn: String?, utls: Boolean, pbk: String?, sid: String?): JSONObject {
        val tls = JSONObject().put("enabled", true).put("server_name", sni)
        if (insecure) tls.put("insecure", true)
        if (!alpn.isNullOrBlank()) tls.put("alpn", JSONArray(alpn.split(',').map { it.trim() }.filter { it.isNotEmpty() }))
        if (utls) tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", fp?.lowercase()?.takeIf { it in FPS } ?: "chrome"))
        if (pbk != null) tls.put("reality", JSONObject().put("enabled", true).put("public_key", pbk).put("short_id", sid.orEmpty()))
        return tls
    }

    /** Returns null when the link uses something this core build cannot run (so the server is skipped). */
    private fun outbound(s: Server, tag: String): JSONObject? {
        val ob = JSONObject().put("tag", tag).put("server", s.host).put("server_port", s.port).put("domain_resolver", "local")
        val r = s.raw
        fun transport(net: String?, path: String?, host: String?): Boolean {
            when (net) {
                null, "", "tcp", "raw", "none" -> {}
                "ws" -> ob.put("transport", JSONObject().put("type", "ws").put("path", path.orEmpty().ifBlank { "/" })
                    .put("headers", JSONObject().put("Host", host.orEmpty().ifBlank { s.host })))
                "grpc" -> ob.put("transport", JSONObject().put("type", "grpc").put("service_name", path.orEmpty()))
                "httpupgrade" -> ob.put("transport", JSONObject().put("type", "httpupgrade").put("path", path.orEmpty().ifBlank { "/" })
                    .put("host", host.orEmpty().ifBlank { s.host }))
                else -> return false
            }
            return true
        }
        when (s.protocol) {
            "VMess" -> {
                val j = JSONObject(b64(r.removePrefix("vmess://")))
                val vid = j.getString("id")
                if (!UUID_RE.matches(vid)) return null
                ob.put("type", "vmess").put("uuid", vid).put("alter_id", j.optInt("aid", 0))
                    .put("security", j.optString("scy").takeIf { it in VMESS_SEC } ?: "auto")
                if (j.optString("tls") == "tls") {
                    val sni = j.optString("sni").ifBlank { j.optString("host").ifBlank { s.host } }
                    ob.put("tls", tlsOf(sni, false, j.optString("fp"), j.optString("alpn"), true, null, null))
                }
                if (!transport(j.optString("net"), j.optString("path"), j.optString("host"))) return null
            }
            "Shadowsocks" -> {
                val u = Uri.parse(r)
                if (u.getQueryParameter("plugin") != null) return null
                val cred = if (u.host != null) {
                    val ui = u.userInfo ?: return null
                    if (ui.contains(':')) ui else b64(ui)
                } else b64(r.removePrefix("ss://").substringBefore('#')).substringBeforeLast('@')
                val method = cred.substringBefore(':')
                val pass = cred.substringAfter(':', "")
                if (method !in SS_METHODS || pass.isEmpty()) return null
                ob.put("type", "shadowsocks").put("method", method).put("password", pass)
            }
            else -> {
                val u = Uri.parse(r)
                val q = { k: String -> u.getQueryParameter(k) }
                val sec = q("security") ?: if (s.protocol == "VLESS") "none" else "tls"
                val sni = q("sni") ?: q("peer") ?: s.host
                val insecure = q("insecure") == "1" || q("allowInsecure") == "1" || q("allow_insecure") == "1"
                val secret = u.userInfo ?: return null
                if (secret.isEmpty()) return null
                val netType = q("type")
                when (s.protocol) {
                    "VLESS" -> {
                        if (!UUID_RE.matches(secret)) return null
                        ob.put("type", "vless").put("uuid", secret)
                        val flow = q("flow")?.trim()
                        if (!flow.isNullOrEmpty()) {
                            // Vision flow only works over TLS/Reality on plain TCP.
                            if (!flow.startsWith("xtls-rprx-vision") || sec == "none" || !(netType.isNullOrEmpty() || netType == "tcp" || netType == "raw")) return null
                            ob.put("flow", "xtls-rprx-vision")
                        }
                    }
                    "Trojan" -> ob.put("type", "trojan").put("password", secret)
                    else -> ob.put("type", "hysteria2").put("password", secret)
                }
                val utls = s.protocol != "Hysteria2"
                if (sec == "reality") {
                    val pbk = q("pbk") ?: return null
                    val sid = q("sid").orEmpty()
                    if (!REALITY_KEY.matches(pbk) || !SHORT_ID.matches(sid)) return null
                    ob.put("tls", tlsOf(sni, false, q("fp"), q("alpn"), true, pbk, sid))
                } else if (sec != "none") {
                    ob.put("tls", tlsOf(sni, insecure, q("fp"), q("alpn"), utls, null, null))
                }
                if (s.protocol == "Hysteria2") {
                    if (q("obfs") == "salamander") ob.put("obfs", JSONObject().put("type", "salamander").put("password", q("obfs-password").orEmpty()))
                } else {
                    val path = if (netType == "grpc") q("serviceName") else q("path")
                    if (!transport(netType, path, q("host"))) return null
                }
            }
        }
        return ob
    }

    fun build(s: Server): Built = build(listOf(s), null, null)

    fun build(servers: List<Server>, prefer: String?, split: Split? = null): Built {
        val obs = JSONArray()
        val used = mutableListOf<Server>()
        for (s in servers) {
            if (used.size >= MAX_POOL_SIZE) break
            if (s.protocol == "WireGuard") continue
            val o = try { outbound(s, "s${used.size}") } catch (e: Exception) { null } ?: continue
            obs.put(o); used.add(s)
        }
        require(used.isNotEmpty()) { "هیچ سرور سازگاری برای این هسته پیدا نشد" }
        val tags = used.indices.map { "s$it" }
        val multi = used.size > 1
        // "auto" = the HOT set (first servers; tested every 30 s, so a dead one is replaced within seconds);
        // "standby" = everything else (tested every 3 min) and the safety net if the whole hot set dies.
        val hotN = minOf(6, used.size)
        val cold = tags.drop(hotN)
        if (multi) obs.put(JSONObject().put("type", "urltest").put("tag", "auto").put("outbounds", JSONArray(tags.take(hotN)))
            .put("url", "https://www.cloudflare.com/cdn-cgi/trace").put("interval", "30s").put("tolerance", 40)
            .put("interrupt_exist_connections", true))
        if (cold.isNotEmpty()) obs.put(JSONObject().put("type", "urltest").put("tag", "standby").put("outbounds", JSONArray(cold))
            .put("url", "https://www.cloudflare.com/cdn-cgi/trace").put("interval", "3m").put("tolerance", 60)
            .put("interrupt_exist_connections", true))
        val pref = if (prefer == null) -1 else used.indexOfFirst { it.id == prefer }
        val def = if (pref >= 0) "s$pref" else if (multi) "auto" else "s0"
        obs.put(JSONObject().put("type", "selector").put("tag", "main")
            .put("outbounds", JSONArray((if (multi) listOf("auto") else emptyList<String>()) + (if (cold.isNotEmpty()) listOf("standby") else emptyList<String>()) + tags))
            .put("default", def).put("interrupt_exist_connections", true))
        obs.put(JSONObject().put("type", "direct").put("tag", "direct"))
        val fin = "main"
        val dnsTls = JSONObject()
            .put("enabled", true)
            .put("server_name", "cloudflare-dns.com")
        // SAEEDVPN_CELLULAR_DNS_V1: resolve proxy endpoints on the physical underlay; send app DoH through the selected VPN outbound.
        val dns = JSONObject().put("servers", JSONArray()
            .put(JSONObject().put("type", "https").put("tag", "remote")
                .put("server", "1.1.1.1").put("server_port", 443)
                .put("path", "/dns-query").put("tls", dnsTls).put("detour", fin))
            .put(JSONObject().put("type", "local").put("tag", "local")))
            .put("final", "remote").put("strategy", "prefer_ipv4")
        // IPv4 + IPv6 addresses on the tunnel: without the IPv6 one, IPv6 traffic would bypass the VPN (a classic leak).
        // DNS strategy is ipv4_only, so apps normally never even ask for IPv6 addresses.
        val tun = JSONObject().put("type", "tun").put("tag", "tun-in")
            .put("address", JSONArray().put("172.19.0.1/30").put("fdfe:dcba:9876::1/126"))
            .put("mtu", 1280).put("auto_route", true).put("strict_route", false).put("stack", "system")
        if (split?.mode == "include") {
            // An empty allow-list must not silently mean "all apps". SplitTunnel.load()
            // includes app.kalan itself so only the VPN app remains routed when no apps
            // are selected, while still allowing its health verifier to test the tunnel.
            tun.put("include_package", JSONArray(split.packages.sorted()))
        } else if (split?.mode == "exclude" && split.packages.isNotEmpty()) {
            tun.put("exclude_package", JSONArray(split.packages.sorted()))
        }
        val route = JSONObject().put("auto_detect_interface", true).put("final", fin).put("default_domain_resolver", "local")
            .put("rules", JSONArray().put(JSONObject().put("action", "sniff"))
                .put(JSONObject().put("protocol", "dns").put("action", "hijack-dns")))
        val json = JSONObject().put("log", JSONObject().put("level", "warn")).put("dns", dns)
            .put("inbounds", JSONArray().put(tun)).put("outbounds", obs).put("route", route).toString()
        return Built(json, used)
    }
}
