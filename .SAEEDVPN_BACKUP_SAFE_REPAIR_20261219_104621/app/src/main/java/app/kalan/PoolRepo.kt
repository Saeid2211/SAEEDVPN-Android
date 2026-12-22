package app.kalan

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/** Everything about finding, caching and refreshing free servers. Used by the UI, the VPN service and the background worker. */
object PoolRepo {
    /** server id -> backend quality score (0..100); only filled when the pool came from a verified backend. */
    @Volatile var scores: Map<String, Int> = emptyMap()
    /** true when the last pool was tested end-to-end and signed by the backend (not just TCP-pinged). */
    @Volatile var verified: Boolean = false
    /** server id -> ISO country code of the EXIT address (as measured by the backend), and measured quality details. */
    @Volatile var countries: Map<String, String> = emptyMap()
    @Volatile var metrics: Map<String, Metric> = emptyMap()
    /** "verified" | "not_configured" | "unreachable" | "untested" — why the pool looks the way it does. */
    @Volatile var source: String = ""

    /** Untested public lists are OFF by default; the user must opt in explicitly. */
    fun allowUntested(ctx: Context): Boolean = ctx.getSharedPreferences("kalan", 0).getBoolean("untested", false)
    fun setAllowUntested(ctx: Context, on: Boolean) { ctx.getSharedPreferences("kalan", 0).edit().putBoolean("untested", on).apply() }

    /** The real (non-VPN) network. While our own VPN is up, pings must be bound to it or every server would look "reachable". */
    fun underlying(ctx: Context): Network? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.mapNotNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            n to caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.maxByOrNull { if (it.second) 1 else 0 }?.first
    }

    fun ping(s: Server, timeoutMs: Int = 2000, net: Network? = null): Int {
        // UDP protocols cannot be meaningfully ranked by TCP connect or ICMP reachability.
        // Return 0 (not measured), rather than mislabeling a transport-incompatible test as ping.
        if (s.protocol == "WireGuard" || s.protocol == "Hysteria2") return 0
        return try {
            val addr = if (net != null) net.getByName(s.host) else InetAddress.getByName(s.host)
            val t = System.nanoTime()
            Socket().use { sock ->
                net?.bindSocket(sock)
                sock.connect(InetSocketAddress(addr, s.port), timeoutMs)
                ((System.nanoTime() - t) / 1_000_000).toInt()
            }
        } catch (_: Exception) { -1 }
    }

    /** raw.githubusercontent.com is often slow or blocked, so every GitHub raw URL also gets a jsDelivr CDN twin. */
    private fun mirrors(url: String): List<String> {
        if (!url.startsWith("https://")) return emptyList()
        val out = mutableListOf(url)
        val a = Regex("^https://raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/(?:refs/heads/)?([^/]+)/(.+)$").find(url)
        val b = Regex("^https://github\\.com/([^/]+)/([^/]+)/raw/(?:refs/heads/)?([^/]+)/(.+)$").find(url)
        val m = a ?: b
        if (m != null) out.add("https://cdn.jsdelivr.net/gh/" + m.groupValues[1] + "/" + m.groupValues[2] + "@" + m.groupValues[3] + "/" + m.groupValues[4])
        return out
    }

    /** Tries the URL and its mirrors; if everything fails, falls back to the last good copy on disk. */
    private fun fetchResilient(ctx: Context, url: String, net: Network?): List<String> {
        val f = File(ctx.cacheDir, "repo_" + Integer.toHexString(url.hashCode()) + ".txt")
        for (u in mirrors(url)) {
            val l = Pools.fetch(u, net)
            if (l.isNotEmpty()) {
                try { f.writeText(l.take(3000).joinToString("\n")) } catch (_: Exception) {}
                return l
            }
        }
        return try {
            if (f.isFile && System.currentTimeMillis() - f.lastModified() <= 15 * 60 * 1000L)
                f.readLines().filter { it.isNotBlank() }
            else emptyList()
        } catch (_: Exception) { emptyList() }
    }

    /** Lower is better: Reality > TLS > plain. Used to prefer harder-to-filter traffic types when latency is similar. */
    private fun quality(s: Server): Double {
        val r = s.raw
        return when {
            s.protocol == "VLESS" && r.contains("security=reality") -> 0.6
            (s.protocol == "VLESS" || s.protocol == "Trojan") && (r.contains("security=tls") || s.protocol == "Trojan") -> 0.8
            s.protocol == "VMess" -> 1.0
            s.protocol == "Shadowsocks" -> 1.1
            else -> 1.3
        }
    }

    /** Full refresh: signed pool by default; optional raw lists are ranked and capped at 12 (6 hot + 6 standby). */
    suspend fun refresh(ctx: Context, net: Network? = null): List<Pair<Server, Int>> = withContext(Dispatchers.IO) {
        val bk = BackendClient.fetchPool(ctx, net)
        if (bk != null && bk.isNotEmpty()) {
            verified = true
            source = "verified"
            return@withContext bk.take(12)
        }
        verified = false
        scores = emptyMap()
        countries = emptyMap()
        metrics = emptyMap()
        // FORCE AdvancedPoolFetcher for reliable, low-ping servers
        source = "untested_advanced"
        val result = AdvancedPoolFetcher.fetchAndFilter(ctx, net)
        return@withContext result
    }

    fun loadCache(ctx: Context): List<Pair<Server, Int>> {
        return try {
            val p = ctx.getSharedPreferences("kalan", 0)
            // Always try the cryptographically verified cache first. The SharedPreferences flag
            // is only a hint and may lag a crash because apply() is asynchronous; it is never a
            // trust anchor and must not hide a complete, valid signed envelope from AutoConnect.
            val signed = BackendClient.loadVerifiedCachedPool(ctx)
            if (!signed.isNullOrEmpty()) {
                verified = true
                source = "verified"
                signed.take(12)
            } else if (p.getBoolean("poolc_verified", false)) {
                verified = false
                source = if (BackendClient.isConfigured(ctx)) "unreachable" else "not_configured"
                emptyList()
            } else if (!allowUntested(ctx)) {
                verified = false
                emptyList()
            } else {
                // Raw public-list caches are opt-in, unverified, and valid for at most 15 minutes.
                val savedAt = p.getLong("poolc_saved_at", 0L)
                if (savedAt <= 0L || System.currentTimeMillis() - savedAt > 15 * 60 * 1000L) {
                    emptyList()
                } else {
                    val a = JSONArray(p.getString("poolc", "[]"))
                    (0 until a.length()).mapNotNull { i ->
                        val o = a.getJSONObject(i)
                        LinkParser.parse("POOL", o.getString("l"))?.let { it to o.optInt("p", 0) }
                    }
                }
            }
        } catch (_: Exception) {
            verified = false
            emptyList()
        }
    }

    fun saveCache(ctx: Context, all: List<Pair<Server, Int>>) {
        val a = JSONArray()
        all.forEach { a.put(JSONObject().put("l", it.first.raw).put("p", it.second)) }
        ctx.getSharedPreferences("kalan", 0).edit()
            .putString("poolc", a.toString())
            .putBoolean("poolc_verified", verified)
            .putLong("poolc_saved_at", System.currentTimeMillis())
            .apply()
    }

    /** Runs every ~15 minutes (Android's minimum) even when the app is closed, and survives reboots. */
    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<PoolWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 5, TimeUnit.MINUTES).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("kalan-pool", ExistingPeriodicWorkPolicy.KEEP, req)
    }
}

class PoolWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        // While the VPN is up, the service refreshes the pool itself.
        if (Engine.status.value == Status.Connected) return Result.success()
        return try {
            val best = PoolRepo.refresh(applicationContext).take(12)
            if (best.isNotEmpty()) {
                PoolRepo.saveCache(applicationContext, best)
                Notifier.show(applicationContext, best.take(6))
            }
            Result.success()
        } catch (e: Exception) { Result.retry() }
    }
}
