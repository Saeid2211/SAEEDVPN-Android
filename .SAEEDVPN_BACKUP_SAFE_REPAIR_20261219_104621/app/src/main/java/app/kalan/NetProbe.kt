package app.kalan

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.telephony.TelephonyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Operator-aware ranking WITHOUT any server-side data about the user: every phone probes the candidate servers from its
 * OWN network (TCP connect + TLS handshake with the server's SNI, which is what most blockers act on) and remembers the
 * result per network/operator. Result per server: >0 = reachable from here (ms), -1 = blocked/unreachable, 0 = not probeable.
 */
object NetProbe {
    // Invalid TLS certificates are accepted only when the imported share link explicitly opts in
    // to insecure TLS. Otherwise the platform trust store is used for the reachability handshake.
    private val explicitlyInsecureTrust = arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    })

    private fun allowsInsecureTls(s: Server): Boolean = try {
        val u = Uri.parse(s.raw)
        listOf("insecure", "allowInsecure", "allow_insecure").any { u.getQueryParameter(it) == "1" }
    } catch (_: Exception) { false }

    /**
     * SAEEDVPN_12_PRINCIPLES_V3
     * Per-install salted network bucket. Raw carrier identifiers and DNS addresses are never
     * stored in the preference key. This is a best-effort network grouping key, not a promise
     * of exact operator/SIM detection (Android and dual-SIM implementations vary).
     */
    fun networkKey(ctx: Context): String {
        return try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val network = PoolRepo.underlying(ctx) ?: return "none"
        val caps = cm.getNetworkCapabilities(network)
        val links = cm.getLinkProperties(network)
        val cellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val transport = when {
            cellular -> "cell"
            wifi -> "wifi"
            else -> "net"
        }
        val operator = if (cellular) {
            val tm = ctx.getSystemService(TelephonyManager::class.java)
            tm?.networkOperator.orEmpty().ifBlank { tm?.simOperator.orEmpty() }
        } else ""
        val dns = links?.dnsServers?.joinToString(",") { it.hostAddress.orEmpty() }.orEmpty()
        val iface = links?.interfaceName.orEmpty()
        val material = "$transport|$operator|$dns|$iface"
        val prefs = ctx.getSharedPreferences("kalan", Context.MODE_PRIVATE)
        var salt = prefs.getString("network_key_salt_v3", null)
        if (salt.isNullOrBlank()) {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            salt = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            prefs.edit().putString("network_key_salt_v3", salt).commit()
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$salt|$material".toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        "$transport:$digest"
        } catch (_: Exception) { "unknown" }
    }

    private fun isReality(s: Server): Boolean = try {
        Uri.parse(s.raw).getQueryParameter("security")?.equals("reality", ignoreCase = true) == true
    } catch (_: Exception) { s.raw.contains("security=reality", ignoreCase = true) }

    private fun tlsName(s: Server): String? {
        if (s.protocol == "Hysteria2" || s.protocol == "WireGuard" || isReality(s)) return null
        return try {
            when (s.protocol) {
                "Trojan" -> Uri.parse(s.raw).getQueryParameter("sni") ?: s.host
                "VMess" -> {
                    val j = JSONObject(LinkParser.b64(s.raw.removePrefix("vmess://")))
                    if (!j.optString("tls").equals("tls", true)) null
                    else j.optString("sni").ifBlank { j.optString("host").ifBlank { s.host } }
                }
                else -> {
                    val u = Uri.parse(s.raw)
                    if (!u.getQueryParameter("security").equals("tls", true)) null
                    else u.getQueryParameter("sni") ?: u.getQueryParameter("peer") ?: s.host
                }
            }
        } catch (_: Exception) { null }
    }

    private fun probeOne(s: Server, net: Network?, timeoutMs: Int = 2500): Int {
        if (s.protocol == "Hysteria2" || s.protocol == "WireGuard" || isReality(s)) return 0
        // Reality uses a protocol-specific TLS handshake; a plain SSLSocket handshake would
        // falsely classify healthy Reality endpoints as blocked. Leave it unmeasured locally.
        return try {
            val addr = if (net != null) net.getByName(s.host) else InetAddress.getByName(s.host)
            val t0 = System.nanoTime()
            val sock = Socket()
            try {
                net?.bindSocket(sock)
                sock.connect(InetSocketAddress(addr, s.port), timeoutMs)
                sock.soTimeout = timeoutMs
                val sni = tlsName(s)
                if (sni != null) {
                    val factory = if (allowsInsecureTls(s)) {
                        val sc = SSLContext.getInstance("TLS")
                        sc.init(null, explicitlyInsecureTrust, SecureRandom())
                        sc.socketFactory
                    } else {
                        SSLSocketFactory.getDefault() as SSLSocketFactory
                    }
                    factory.createSocket(sock, sni, s.port, true).use { tlsSocket ->
                        (tlsSocket as SSLSocket).startHandshake()
                    }
                }
                maxOf(1, ((System.nanoTime() - t0) / 1_000_000).toInt())
            } finally { try { sock.close() } catch (_: Exception) {} }
        } catch (_: Exception) { -1 }
    }

    suspend fun probe(servers: List<Server>, net: Network?): Map<String, Int> = withContext(Dispatchers.IO) {
        val sem = Semaphore(16)
        coroutineScope { servers.map { s -> async { sem.withPermit { s.id to probeOne(s, net) } } }.awaitAll() }.toMap()
    }

    fun save(ctx: Context, key: String, res: Map<String, Int>) {
        if (key == "none" || key == "unknown") return
        val r = JSONObject()
        res.forEach { (k, v) -> r.put(k, v) }
        ctx.getSharedPreferences("kalan", 0).edit().putString("probe_$key", JSONObject().put("t", System.currentTimeMillis()).put("r", r).toString()).apply()
    }

    fun load(ctx: Context, key: String, maxAgeMs: Long = 20 * 60_000L): Map<String, Int>? = try {
        val o = JSONObject(ctx.getSharedPreferences("kalan", 0).getString("probe_$key", null) ?: "")
        if (System.currentTimeMillis() - o.getLong("t") > maxAgeMs) null
        else { val r = o.getJSONObject("r"); r.keys().asSequence().associateWith { r.getInt(it) } }
    } catch (_: Exception) { null }
}
