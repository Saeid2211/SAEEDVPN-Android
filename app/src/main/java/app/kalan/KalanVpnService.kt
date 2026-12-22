package app.kalan

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import androidx.core.app.NotificationCompat
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.LogIterator
import io.nekohasekai.libbox.OutboundGroupIterator
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.HttpURLConnection
import java.net.URL
import java.net.InetAddress
import java.net.NetworkInterface as JNetworkInterface

fun fmtRate(b: Long): String = when {
    b < 1024 -> "$b B/s"
    b < 1024 * 1024 -> "%.1f KB/s".format(b / 1024.0)
    else -> "%.2f MB/s".format(b / 1048576.0)
}

/** Shared state between the VPN service and the UI. */
object Engine {
    /** Servers in tag order s0..sN of the running urltest group (set by the ViewModel before start). */
    @Volatile var group: List<Server> = emptyList()
    val up = MutableStateFlow(0L)        // bytes/s
    val down = MutableStateFlow(0L)      // bytes/s
    val delays = MutableStateFlow<Map<String, Int>>(emptyMap())   // server.id -> real urltest delay (ms); -1 = tested dead
    val active = MutableStateFlow<String?>(null)                  // server.id currently selected by urltest
    @Volatile var autoTestRequestedAt: Long = 0L
    @Volatile var standbyTestRequestedAt: Long = 0L
    val invalidIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    val status = MutableStateFlow(Status.Disconnected)
    val error = MutableStateFlow<String?>(null)
    val since = MutableStateFlow(0L)
    @Volatile var startedAt: Long = 0L   // when the current connect/reload began (for "tests have settled" logic)
    val upTotal = MutableStateFlow(0L)    // bytes sent / received in the current session (shown in stats)
    val downTotal = MutableStateFlow(0L)
    @Volatile var alwaysOn: Boolean? = null     // system "Always-on VPN" / "Block connections without VPN" (kill switch), when known
    @Volatile var lockdown: Boolean? = null
    @Volatile var mainSel: String? = null
    val event = MutableStateFlow<String?>(null)    // short human-readable notice ("switched to a backup server")
    val alive = MutableStateFlow(-1)     // how many outbounds of the urltest group currently answer (-1 = unknown)
    @Volatile var wireGuardSession = false         // true while WireGuard is connecting or active
    // SAEEDVPN_OPERATOR_RELATIVE_REAL_SPEED_V2
    val speedByServer = MutableStateFlow<Map<String, Double>>(emptyMap())
    val operatorSpeedMbps = MutableStateFlow(0.0)
    val speedCompareBusy = MutableStateFlow(false)
    val speedCompareDone = MutableStateFlow(false)
    val speedCompareMessage = MutableStateFlow<String?>(null)
}

/** Stable WireGuard tunnel identity shared by the ViewModel and Quick Settings tile. */
class KTunnel : com.wireguard.android.backend.Tunnel {
    override fun getName() = "kalan" // keep the existing tunnel key for upgrade compatibility
    override fun onStateChange(newState: com.wireguard.android.backend.Tunnel.State) {
        if (newState == com.wireguard.android.backend.Tunnel.State.DOWN) {
            Engine.wireGuardSession = false
            Engine.status.value = Status.Disconnected
            Engine.since.value = 0L
        }
    }
}

class StringArray(items: List<String>) : StringIterator {
    private val iter = items.iterator()
    private val n = items.size
    override fun len(): Int = n
    override fun hasNext(): Boolean = iter.hasNext()
    override fun next(): String = iter.next()
}

class InterfaceArray(items: List<NetworkInterface>) : NetworkInterfaceIterator {
    private val iter = items.iterator()
    override fun next(): NetworkInterface = iter.next()
    override fun hasNext(): Boolean = iter.hasNext()
}

/** Resolves names through the underlying (non-VPN) network so DNS never loops into our own tunnel. */
class LocalResolver(private val networks: () -> List<Network>) : LocalDNSTransport {
    override fun raw(): Boolean = false

    override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
        try {
            for (candidate in networks()) {
                try {
                    val addresses = candidate.getAllByName(domain).filter {
                        when (network) {
                            "ip4" -> it is Inet4Address
                            "ip6" -> it is Inet6Address
                            else -> true
                        }
                    }
                    if (addresses.isNotEmpty()) {
                        ctx.success(addresses.mapNotNull { it.hostAddress }.joinToString("\n"))
                        return
                    }
                } catch (_: Exception) {
                    // Try the next non-VPN network; never recurse into the VPN's own DNS.
                }
            }
            ctx.errorCode(3)
        } catch (_: Throwable) {
            ctx.errorCode(3)
        }
    }

    override fun exchange(ctx: ExchangeContext, message: ByteArray) { ctx.errorCode(2) }
}

class KalanVpnService : VpnService() {
    companion object {
        const val ACTION_START = "app.kalan.START"
        const val ACTION_STOP = "app.kalan.STOP"
        const val ACTION_COMPARE_SPEED = "app.kalan.COMPARE_OPERATOR_SPEED"
        const val EXTRA_CONFIG = "config"
        private var setupDone = false
    }

    private val exec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } }
    private var server: CommandServer? = null
    private var client: CommandClient? = null
    private var tun: ParcelFileDescriptor? = null
    private var monitorCb: ConnectivityManager.NetworkCallback? = null
    @Volatile private var underlying: Network? = null

    /** All usable physical networks, ordered with validated networks first; VPN networks are excluded. */
    private fun underlyingCandidates(): List<Network> {
        val cm = getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.mapNotNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) null
            else n to caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.sortedByDescending { it.second }.map { it.first }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {   // the system restarted us after killing the process: bring the tunnel back with the last session
            val saved = if (server == null && Engine.status.value == Status.Disconnected) loadSession() else null
            if (saved == null) { stopSelf(); return START_NOT_STICKY }
            if (!goForeground()) { stopSelf(); return START_NOT_STICKY }
            startEngine(saved)
            return START_STICKY
        }
        val action = intent.action
        if (action == ACTION_COMPARE_SPEED) {
            if (Engine.status.value != Status.Connected || server == null) {
                Engine.speedCompareMessage.value = "ابتدا VPN را با حالت خودکار متصل کنید"
                return START_STICKY
            }
            if (Engine.wireGuardSession) {
                Engine.speedCompareMessage.value = "مقایسه چندسروری در نشست WireGuard پشتیبانی نمی‌شود؛ از استخر sing-box استفاده کنید"
                return START_STICKY
            }
            if (!Engine.speedCompareBusy.value) {
                Engine.speedCompareBusy.value = true
                Engine.speedCompareDone.value = false
                Engine.speedByServer.value = emptyMap()
                Engine.operatorSpeedMbps.value = 0.0
                Engine.speedCompareMessage.value = "در حال اندازه‌گیری سرعت مستقیم اپراتور…"
                try { Thread({ runOperatorRelativeSpeedBenchmark() }, "SaeedVPN-operator-speed").apply { isDaemon = true }.start() }
                catch (e: Exception) { Engine.speedCompareBusy.value = false; Engine.speedCompareMessage.value = "شروع آزمون ممکن نشد: ${e.message}" }
            }
            return START_STICKY
        }
        val cfg = intent.getStringExtra(EXTRA_CONFIG)
        if (action == ACTION_START && cfg != null) {
            // The VPN service must be promoted before doing any setup or network work.
            if (!goForeground()) { stopSelf(); return START_NOT_STICKY }
            if (server == null && Engine.status.value == Status.Disconnected) { saveSession(cfg); startEngine(cfg) }
            return START_STICKY
        }
        if (action == ACTION_STOP) { stopEngine(); return START_NOT_STICKY }
        stopSelf()
        return START_NOT_STICKY
    }

    private fun sessionFile() = java.io.File(filesDir, "last_session.json")

    private fun saveSession(cfg: String) {
        try {
            val links = org.json.JSONArray()
            Engine.group.forEach { links.put(it.raw) }
            // Persist only candidate share links. A serialized sing-box config is never
            // a trust anchor; loadSession() rebuilds it from the latest signed pool.
            sessionFile().writeText(org.json.JSONObject().put("version", 1).put("links", links).toString())
        } catch (_: Throwable) {}
    }

    private fun loadSession(): String? {
        return try {
            val o = org.json.JSONObject(sessionFile().readText())
            val ls = o.getJSONArray("links")
            val saved = (0 until ls.length()).mapNotNull { LinkParser.parse("POOL", ls.getString(it)) }
            if (saved.isEmpty()) null
            else {
                // A saved session is not a trust anchor. Resume only if its candidates still occur in
                // the latest signed, unexpired pool; manual/raw-list sessions never auto-resume.
                val trusted = BackendClient.loadVerifiedCachedPool(this)?.take(MAX_POOL_SIZE)?.map { it.first }
                if (trusted.isNullOrEmpty()) null
                else {
                    val allowedIds = trusted.map { it.id }.toSet()
                    val resumed = saved.filter { it.id in allowedIds }
                    if (resumed.isEmpty()) null
                    else {
                        val built = SingBoxConfig.build(resumed, null, SplitTunnel.load(this))
                        Engine.group = built.used
                        built.json
                    }
                }
            }
        } catch (_: Throwable) { null }
    }

    @Volatile private var lastSwitch = 0L

    private fun event(msg: String) {
        Engine.event.value = msg
        Thread {
            try { Thread.sleep(12_000) } catch (_: InterruptedException) {}
            if (Engine.event.value == msg) Engine.event.value = null
        }.start()
    }

    private fun switchMain(tag: String, msg: String) {
        Thread {
            try {
                val c = client ?: return@Thread
                c.selectOutbound("main", tag)
                Engine.mainSel = tag
                event(msg)
            } catch (_: Throwable) {}
        }.start()
    }

    /** Requests a real sing-box URL test and records when this group's result can be judged complete. */
    private fun requestUrlTest(tag: String) {
        val c = client ?: return
        val now = System.currentTimeMillis()
        when (tag) {
            "auto" -> {
                if (now - Engine.autoTestRequestedAt < 5_000L) return
                Engine.autoTestRequestedAt = now
            }
            "standby" -> {
                if (now - Engine.standbyTestRequestedAt < 5_000L) return
                Engine.standbyTestRequestedAt = now
            }
            else -> return
        }
        try { c.urlTest(tag) } catch (_: Throwable) {}
    }

    /** Verify actual HTTPS traffic through the newly-created TUN, using independent providers. */
    private fun probeTunnel(): Boolean = TunnelVerifier.check(this)

    /**
     * Real operator-relative benchmark. Direct samples are bound to the physical underlay
     * Network; candidate samples use the app's normal route through exactly one selected
     * sing-box outbound. A candidate is discarded unless its observed public egress IP
     * differs from the direct carrier IP.
     */
    // SAEEDVPN_SPEED_DIAGNOSTICS_V2: preserve the exact DNS/TLS/HTTP failure reason.
    private fun fetchPublicIpDetailed(network: Network?): Pair<String?, String?> {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL("https://www.cloudflare.com/cdn-cgi/trace?saeed=${System.nanoTime()}")
            connection = (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Cache-Control", "no-store, no-cache")
            connection.setRequestProperty("User-Agent", "SaeedVPN-Operator-Speed/2.0")
            val code = connection.responseCode
            if (code !in 200..299) return null to "HTTP_$code"
            val body = connection.inputStream.bufferedReader().use { it.readText().take(16_384) }
            val ip = Regex("(?m)^ip=([^\r\n]+)$").find(body)?.groupValues?.get(1)?.trim()
            if (ip.isNullOrBlank()) null to "TRACE_RESPONSE_HAS_NO_IP" else ip to null
        } catch (e: Exception) {
            null to "${e.javaClass.simpleName}: ${e.message ?: "no detail"}"
        } finally {
            try { connection?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun fetchPublicIp(network: Network?): String? = fetchPublicIpDetailed(network).first

    /** Download a known amount of real HTTPS data and calculate Mbps from bytes/time. */
    private fun downloadMbps(network: Network?, byteCount: Long = 2_000_000L): Double {
        var connection: HttpURLConnection? = null
        try {
            val url = URL("https://speed.cloudflare.com/__down?bytes=$byteCount&saeed=${System.nanoTime()}")
            connection = (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 22_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Cache-Control", "no-store, no-cache")
            connection.setRequestProperty("Pragma", "no-cache")
            connection.setRequestProperty("User-Agent", "SaeedVPN-Operator-Speed/2.0")
            val started = System.nanoTime()
            val response = connection.responseCode
            if (response !in 200..299) throw java.io.IOException("HTTP $response")
            var received = 0L
            val deadline = android.os.SystemClock.elapsedRealtime() + 26_000L
            connection.inputStream.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (received < byteCount && android.os.SystemClock.elapsedRealtime() < deadline) {
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), byteCount - received).toInt())
                    if (count < 0) break
                    if (count > 0) received += count
                }
            }
            val elapsedSeconds = (System.nanoTime() - started) / 1_000_000_000.0
            if (received < (byteCount * 0.90).toLong() || elapsedSeconds <= 0.08) {
                throw java.io.IOException("نمونه ناقص بود: $received از $byteCount بایت")
            }
            return received * 8.0 / elapsedSeconds / 1_000_000.0
        } finally {
            try { connection?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun awaitSelectedOutbound(serverId: String, tag: String, timeoutMs: Long = 10_000L): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (Engine.status.value != Status.Connected) return false
            if (Engine.mainSel == tag && Engine.active.value == serverId) {
                try { Thread.sleep(900) } catch (_: InterruptedException) { return false }
                return Engine.status.value == Status.Connected && Engine.mainSel == tag && Engine.active.value == serverId
            }
            try { Thread.sleep(250) } catch (_: InterruptedException) { return false }
        }
        return false
    }

    private fun persistOperatorSpeedReport(baseline: Double, results: Map<String, Double>) {
        try {
            val speedObject = org.json.JSONObject()
            results.forEach { (id, value) -> speedObject.put(id, value) }
            val report = org.json.JSONObject()
                .put("time", System.currentTimeMillis())
                .put("baseline_mbps", baseline)
                .put("speeds_mbps", speedObject)
                .put("candidate_ids", org.json.JSONArray(Engine.group.map { it.id }))
            val key = NetProbe.networkKey(applicationContext)
            getSharedPreferences("kalan", 0).edit().putString("operator_speed_${key}", report.toString()).apply()
        } catch (_: Throwable) {}
    }

    private fun runOperatorRelativeSpeedBenchmark() {
        val groupSnapshot = Engine.group.toList()
        // SAEEDVPN_BENCHMARK_NETWORK_PIN_V1: one benchmark must use one physical network key.
        val benchmarkNetworkKey = NetProbe.networkKey(applicationContext)
        val originalSelector = Engine.mainSel?.takeIf { it == "auto" || it == "standby" || it.matches(Regex("s\\d+")) }
            ?: if (groupSnapshot.size > 1) "auto" else "s0"
        val results = linkedMapOf<String, Double>()
        val diagnostics = linkedMapOf<String, String>()
        var completed = false
        try {
            if (groupSnapshot.size < 2) throw IllegalStateException("حداقل دو سرور در گروه اتصال نیست")
            val physical = underlying ?: underlyingCandidates().firstOrNull()
                ?: PoolRepo.underlying(applicationContext)
                ?: throw IllegalStateException("شبکه مستقیم اپراتور پیدا نشد")
            val directIpProbe = fetchPublicIpDetailed(physical)
            val directIp = directIpProbe.first
                ?: throw IllegalStateException("DIRECT_IP_FAILED: ${directIpProbe.second ?: "unknown"}")

            Engine.speedCompareMessage.value = "سنجش سرعت مستقیم اپراتور…"
            val direct1 = downloadMbps(physical, 2_000_000L)
            val direct2 = downloadMbps(physical, 2_000_000L)
            val initialBaseline = (direct1 + direct2) / 2.0
            if (initialBaseline <= 0.0) throw IllegalStateException("سرعت مستقیم اپراتور معتبر نیست")
            Engine.operatorSpeedMbps.value = initialBaseline

            groupSnapshot.forEachIndexed { index, candidate ->
                if (Engine.status.value != Status.Connected) throw IllegalStateException("اتصال VPN در حین آزمون قطع شد")
                if (NetProbe.networkKey(applicationContext) != benchmarkNetworkKey) {
                    throw IllegalStateException("شبکهٔ اپراتور هنگام آزمون تغییر کرد؛ نتایج ترکیبی معتبر نیستند. آزمون را دوباره اجرا کنید.")
                }
                val tag = "s$index"
                Engine.speedCompareMessage.value = "سنجش واقعی ${index + 1}/${groupSnapshot.size}: ${candidate.protocol}"
                try {
                    client?.selectOutbound("main", tag) ?: throw IllegalStateException("SELECTOR_CLIENT_UNAVAILABLE")
                    if (!awaitSelectedOutbound(candidate.id, tag)) {
                        diagnostics[candidate.id] = "SELECTOR_TIMEOUT expected=$tag actual=${Engine.mainSel ?: "?"} active=${Engine.active.value ?: "?"}"
                        Engine.speedCompareMessage.value = "انتخاب خروجی ${index + 1}/${groupSnapshot.size} تأیید نشد؛ ${diagnostics[candidate.id]}"
                        return@forEachIndexed
                    }
                    val tunnelIpProbe = fetchPublicIpDetailed(null)
                    val tunnelIp = tunnelIpProbe.first
                    if (tunnelIp.isNullOrBlank()) {
                        diagnostics[candidate.id] = "EGRESS_IP_FAILED ${tunnelIpProbe.second ?: "unknown"}"
                        return@forEachIndexed
                    }
                    // Same egress IP can be shared NAT; record it as inconclusive, not as a dead server.
                    if (tunnelIp == directIp) {
                        diagnostics[candidate.id] = "EGRESS_EQUALS_DIRECT_IP (route not proven)"
                        return@forEachIndexed
                    }
                    val sample1 = downloadMbps(null, 2_000_000L)
                    val measured = if (sample1 >= initialBaseline * 0.90) {
                        val sample2 = downloadMbps(null, 2_000_000L)
                        (sample1 + sample2) / 2.0
                    } else sample1
                    results[candidate.id] = measured
                    diagnostics[candidate.id] = "MEASURED ${"%.2f".format(java.util.Locale.US, measured)} Mbps"
                    Engine.speedByServer.value = results.toMap()
                } catch (e: Exception) {
                    diagnostics[candidate.id] = "${e.javaClass.simpleName}: ${e.message ?: "no detail"}".take(180)
                }
            }

            if (Engine.status.value != Status.Connected) throw IllegalStateException("تونل در پایان آزمون فعال نیست")
            if (results.isEmpty()) {
                val detail = groupSnapshot.joinToString(" | ") { candidate ->
                    "${candidate.protocol}/${candidate.id.take(6)}=${diagnostics[candidate.id] ?: "NOT_TESTED"}"
                }.take(1000)
                throw IllegalStateException("NO_VALID_TUNNEL_DOWNLOAD (${groupSnapshot.size} candidates). $detail")
            }
            val finalIp = fetchPublicIp(physical)
            if (finalIp.isNullOrBlank() || finalIp != directIp) {
                throw IllegalStateException("شبکه مستقیم اپراتور حین آزمون تغییر کرد؛ دوباره مقایسه کنید")
            }
            val finalBaseline = downloadMbps(physical, 2_000_000L)
            val operatorReference = (initialBaseline + finalBaseline) / 2.0
            Engine.operatorSpeedMbps.value = operatorReference
            Engine.speedByServer.value = results.toMap()
            persistOperatorSpeedReport(operatorReference, results)

            val fasterCount = results.values.count {
                it >= operatorReference * 1.05 && it - operatorReference >= 0.25
            }
            val measuredCount = results.size
            val detail = groupSnapshot.joinToString(" | ") { candidate ->
                "${candidate.protocol}/${candidate.id.take(6)}=${diagnostics[candidate.id] ?: "NOT_TESTED"}"
            }.take(1000)
            Engine.speedCompareMessage.value = (if (fasterCount > 0) {
                "$fasterCount سرور سریع‌تر از اپراتور تأیید شد؛ $measuredCount از ${groupSnapshot.size} سرور اندازه‌گیری شد"
            } else {
                "هیچ سروری با اختلاف قابل‌اعتماد سریع‌تر از اپراتور نبود؛ $measuredCount از ${groupSnapshot.size} سرور اندازه‌گیری شد؛ سرعت‌های کمتر هم در فهرست نمایش داده می‌شوند"
            }) + "\n" + detail
            Engine.speedCompareDone.value = true
            completed = true
        } catch (e: Exception) {
            val detail = groupSnapshot.joinToString(" | ") { candidate ->
                "${candidate.protocol}/${candidate.id.take(6)}=${diagnostics[candidate.id] ?: "NOT_TESTED"}"
            }.take(1000)
            Engine.speedCompareMessage.value = "مقایسه سرعت کامل نشد: ${e.message ?: e.javaClass.simpleName}\n$detail"
            Engine.speedCompareDone.value = false
        } finally {
            try { client?.selectOutbound("main", originalSelector) } catch (_: Throwable) {}
            if (!completed) {
                Engine.speedByServer.value = emptyMap()
                Engine.operatorSpeedMbps.value = 0.0
            }
            Engine.speedCompareBusy.value = false
        }
    }

    /** Return null only after real HTTPS has crossed the tunnel; otherwise return per-provider diagnostics. */
    private fun awaitInitialTunnel(): String? {
        val deadline = android.os.SystemClock.elapsedRealtime() + 40_000L
        var attempt = 0
        var lastFailure = "هیچ پاسخ HTTPS دریافت نشد"
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val result = TunnelVerifier.checkDetailed(this)
            if (result.success) {
                // A singleton has no sing-box urltest group; count its measured HTTPS probe.
                if (Engine.group.size == 1) {
                    val only = Engine.group.first()
                    val elapsed = result.elapsedMs.coerceAtLeast(1)
                    Engine.delays.value = Engine.delays.value + (only.id to elapsed)
                    Engine.active.value = only.id
                    Engine.alive.value = 1
                }
                return null
            }
            lastFailure = result.detail
            attempt++
            // First test the hot group; if the user's manually selected outbound failed,
            // move the selector to auto. Then test and switch to standby as a second line of defense.
            if (Engine.group.size > 1 && attempt == 1) requestUrlTest("auto")
            if (Engine.group.size > 1 && attempt == 2 && Engine.mainSel != "auto")
                switchMain("auto", "سرور انتخابی پاسخ نداد؛ انتخاب خودکار سرور سالم")
            if (Engine.group.size > 6 && attempt == 3) requestUrlTest("standby")
            if (Engine.group.size > 6 && attempt == 5 && Engine.mainSel != "standby")
                switchMain("standby", "گروه اصلی پاسخ نداد؛ آزمایش سرورهای پشتیبان")
            try { Thread.sleep(1800) } catch (_: InterruptedException) { return "آزمون اتصال لغو شد؛ $lastFailure" }
        }
        return lastFailure
    }

    /**
     * Fast watchdog: every 8 s one tiny request THROUGH the tunnel. Two misses -> force a re-test of the hot set (sing-box then
     * switches to the best live server); four misses -> move to the standby set. Skipped while the phone itself is offline.
     */
    private fun startFast() {
        val my = gen
        Thread {
            var fails = 0
            while (my == gen && Engine.status.value != Status.Disconnected) {
                try { Thread.sleep(8_000) } catch (_: InterruptedException) { return@Thread }
                if (my != gen || Engine.status.value != Status.Connected) continue
                if (Engine.speedCompareBusy.value) continue // benchmark owns the selector until it restores the prior route
                if (System.currentTimeMillis() - Engine.startedAt < 20_000) continue
                if (PoolRepo.underlying(applicationContext) == null) { fails = 0; continue }
                if (probeTunnel()) { fails = 0; continue }
                fails++
                try {
                    if (fails == 2) {
                        requestUrlTest("auto")
                        if (Engine.mainSel != "auto") switchMain("auto", "اتصال پاسخ نمی‌دهد؛ انتخاب خودکار سرور سالم")
                    }
                    if (fails == 4 && Engine.group.size > 6) {
                        requestUrlTest("standby")
                        if (Engine.mainSel != "standby") switchMain("standby", "گروه اصلی پاسخ نمی‌دهد؛ انتقال به پشتیبان")
                    }
                } catch (_: Throwable) {}
            }
        }.start()
    }

    override fun onRevoke() { stopEngine() }
    override fun onDestroy() {
        gen++
        try { client?.disconnect() } catch (_: Throwable) {}
        try { server?.closeService() } catch (_: Throwable) {}
        try { server?.close() } catch (_: Throwable) {}
        server = null; client = null
        try { tun?.close() } catch (_: Throwable) {}
        for (p in oldTuns) { try { p.close() } catch (_: Throwable) {} }
        if (!Engine.wireGuardSession) Engine.status.value = Status.Disconnected
        exec.shutdown()
        super.onDestroy()
    }

    private var lastNotif = 0L

    private fun buildNotif(text: String) = NotificationCompat.Builder(this, "vpn").setSmallIcon(android.R.drawable.ic_lock_lock)
        .setContentTitle("SAEED VPN").setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setOnlyAlertOnce(true).setOngoing(true).build()

    private fun goForeground(): Boolean = try {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel("vpn", "SAEED VPN", NotificationManager.IMPORTANCE_LOW)
        )
        val n = buildNotif("در حال اتصال…")
        if (Build.VERSION.SDK_INT >= 34) {
            // A live VPN app is eligible for the systemExempted FGS type on Android 14+.
            startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } else {
            startForeground(2, n)
        }
        true
    } catch (e: Exception) {
        Engine.error.value = "شروع سرویس پس‌زمینه ناموفق بود: ${e.message ?: e.javaClass.simpleName}"
        false
    }

    private fun updateNotif() {
        val now = System.currentTimeMillis()
        if (now - lastNotif < 1500) return
        lastNotif = now
        val activeServer = Engine.group.firstOrNull { it.id == Engine.active.value }
        val name = activeServer?.let { "سرور ${it.id.take(6).uppercase()}" }
        val text = "↓ " + fmtRate(Engine.down.value) + "   ↑ " + fmtRate(Engine.up.value) + (if (name != null) "\n$name" else "")
        try { getSystemService(NotificationManager::class.java).notify(2, buildNotif(text)) } catch (_: Throwable) {}
    }

    private fun startEngine(cfg: String) {
        Engine.error.value = null
        Engine.startedAt = System.currentTimeMillis()
        Engine.upTotal.value = 0; Engine.downTotal.value = 0
        Engine.status.value = Status.Connecting
        exec.execute {
            try {
                if (!setupDone) {
                    val o = SetupOptions()
                    o.basePath = filesDir.path
                    o.workingPath = (getExternalFilesDir(null) ?: filesDir).path
                    o.tempPath = cacheDir.path
                    o.logMaxLines = 2000
                    o.fixAndroidStack = Build.VERSION.SDK_INT in 31..33
                    Libbox.setup(o)
                    setupDone = true
                }
                if (underlying == null) underlying = underlyingCandidates().firstOrNull()
                Engine.delays.value = emptyMap()
                Engine.invalidIds.clear()
                Engine.autoTestRequestedAt = 0L
                Engine.standbyTestRequestedAt = 0L
                Engine.active.value = null
                Engine.mainSel = null
                Engine.alive.value = -1
                val okCfg = checkAndPrune(cfg)
                val srv = CommandServer(CmdHandler(), Platform())
                server = srv
                srv.start()
                val ov = OverrideOptions()
                ov.includePackage = StringArray(emptyList())
                ov.excludePackage = StringArray(emptyList())
                srv.startOrReloadService(okCfg, ov)
                val opt = CommandClientOptions()
                opt.addCommand(Libbox.CommandStatus)
                opt.addCommand(Libbox.CommandGroup)
                opt.setStatusInterval(1_000_000_000L)
                val c = CommandClient(StatsHandler(), opt)
                c.connect()
                client = c
                if (Engine.group.size > 1) requestUrlTest("auto")
                if (Engine.group.size > 6) requestUrlTest("standby")
                val verificationFailure = awaitInitialTunnel()
                if (verificationFailure != null) {
                    throw IllegalStateException("تونل ساخته شد، اما عبور واقعی HTTPS تأیید نشد. جزئیات: $verificationFailure")
                }
                Engine.since.value = System.currentTimeMillis()
                if (Build.VERSION.SDK_INT >= 29) { Engine.alwaysOn = isAlwaysOn; Engine.lockdown = isLockdownEnabled }
                Engine.status.value = Status.Connected
                startHealth()
                startFast()
            } catch (e: Throwable) {
                Engine.error.value = "اتصال ناموفق: ${e.message}"
                stopEngine()
            }
        }
    }

    /** The core rejects the whole config if ONE outbound is invalid (common with junk public links): drop it and retry. */
    private fun checkAndPrune(cfg: String): String {
        var cur = cfg
        val originalGroup = Engine.group
        repeat(16) {
            try {
                Libbox.checkConfig(cur)
                // Keep the original tag index map: pruning removes an outbound but does NOT renumber
                // surviving sN tags. StatsHandler resolves sN against this original list.
                Engine.group = originalGroup
                return cur
            } catch (e: Exception) {
                val msg = e.message ?: "unknown"
                val m = Regex("outbounds?\\[([^\\]]+)\\]").find(msg)
                    ?: throw Exception("کانفیگ نامعتبر: $msg")
                val token = m.groupValues[1]
                val tag = if (token.startsWith("s")) token else {
                    val index = token.toIntOrNull() ?: throw Exception("کانفیگ نامعتبر: $msg")
                    org.json.JSONObject(cur).getJSONArray("outbounds").optJSONObject(index)?.optString("tag")
                        .orEmpty().takeIf { it.isNotBlank() } ?: throw Exception("کانفیگ نامعتبر: $msg")
                }
                if (!tag.matches(Regex("s\\d+"))) throw Exception("هسته بخش غیرسروری کانفیگ را رد کرد: $tag؛ $msg")
                tag.removePrefix("s").toIntOrNull()?.let { index -> Engine.group.getOrNull(index)?.id?.let { Engine.invalidIds.add(it) } }
                cur = dropOutbound(cur, tag) ?: throw Exception("کانفیگ نامعتبر: $msg")
            }
        }
        throw Exception("بیش از حد سرور نامعتبر در فهرست بود")
    }

    private fun dropOutbound(cfg: String, tag: String): String? {
        val root = org.json.JSONObject(cfg)
        val obs = root.getJSONArray("outbounds")
        val keep = org.json.JSONArray()
        var removed = false
        for (i in 0 until obs.length()) {
            val o = obs.getJSONObject(i)
            if (o.optString("tag") == tag) { removed = true; continue }
            val type = o.optString("type")
            if (type == "urltest" || type == "selector") {
                val arr = o.getJSONArray("outbounds")
                val na = org.json.JSONArray()
                for (k in 0 until arr.length()) if (arr.getString(k) != tag) na.put(arr.getString(k))
                o.put("outbounds", na)
                if (type == "selector" && o.optString("default") == tag) o.put("default", na.optString(0))
            }
            keep.put(o)
        }
        if (!removed) return null
        // a urltest group left without members is invalid: drop it and every reference to it
        val empty = mutableSetOf<String>()
        val finalList = org.json.JSONArray()
        for (i in 0 until keep.length()) {
            val o = keep.getJSONObject(i)
            if (o.optString("type") == "urltest" && o.getJSONArray("outbounds").length() == 0) empty.add(o.optString("tag")) else finalList.put(o)
        }
        if (empty.isNotEmpty()) for (i in 0 until finalList.length()) {
            val o = finalList.getJSONObject(i)
            if (o.optString("type") == "selector") {
                val arr = o.getJSONArray("outbounds"); val na = org.json.JSONArray()
                for (k in 0 until arr.length()) if (arr.getString(k) !in empty) na.put(arr.getString(k))
                o.put("outbounds", na)
                if (o.optString("default") in empty) o.put("default", na.optString(0))
            }
        }
        root.put("outbounds", finalList)
        return root.toString()
    }

    private fun stopEngine() {
        try { exec.execute {
            gen++
            try { sessionFile().delete() } catch (_: Throwable) {}
            if (Engine.status.value == Status.Connected && Engine.since.value > 0) {
                try { Stats.record(applicationContext, Session(Engine.since.value, System.currentTimeMillis() - Engine.since.value, Engine.upTotal.value, Engine.downTotal.value)) } catch (_: Throwable) {}
            }
            try { client?.disconnect() } catch (_: Throwable) {}
            client = null
            Engine.up.value = 0; Engine.down.value = 0; Engine.active.value = null
            try { server?.closeService() } catch (_: Throwable) {}
            try { server?.close() } catch (_: Throwable) {}
            server = null
            try { tun?.close() } catch (_: Throwable) {}
            tun = null
            for (p in oldTuns) { try { p.close() } catch (_: Throwable) {} }
            oldTuns.clear()
            if (!Engine.wireGuardSession) Engine.status.value = Status.Disconnected
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    private var gen = 0
    private val oldTuns = mutableListOf<ParcelFileDescriptor>()

    private fun overrideOpts(): OverrideOptions {
        val ov = OverrideOptions()
        ov.includePackage = StringArray(emptyList())
        ov.excludePackage = StringArray(emptyList())
        return ov
    }

    /**
     * Background watchdog while connected: every minute checks how many servers really answer.
     * If fewer than 2 do, it fetches a fresh pool and hot-reloads the config. Every 30 min it also refreshes the cache.
     */
    private fun startHealth() {
        val my = ++gen
        Thread {
            var lastReload = 0L
            var lastRefresh = System.currentTimeMillis()
            while (my == gen && Engine.status.value != Status.Disconnected) {
                try { Thread.sleep(60_000) } catch (_: InterruptedException) { return@Thread }
                if (my != gen || Engine.status.value != Status.Connected) continue
                if (Engine.speedCompareBusy.value) continue // do not refresh/reload the candidate group during the benchmark
                val now = System.currentTimeMillis()
                val settled = now - Engine.startedAt > 90_000
                val alive = Engine.alive.value
                if (settled && alive in 0..1 && now - lastReload > 5 * 60_000) {
                    lastReload = now
                    reloadWithFreshPool()
                } else if (now - lastRefresh > 30 * 60_000) {
                    lastRefresh = now
                    try { val fresh = runBlocking { PoolRepo.refresh(applicationContext, underlying ?: PoolRepo.underlying(applicationContext)) }; if (fresh.isNotEmpty()) PoolRepo.saveCache(applicationContext, fresh) } catch (_: Throwable) {}
                }
            }
        }.start()
    }

    private fun reloadWithFreshPool() {
        try {
                val fresh = runBlocking { PoolRepo.refresh(applicationContext, underlying ?: PoolRepo.underlying(applicationContext)) }.take(MAX_POOL_SIZE)
            if (fresh.isEmpty()) return
            PoolRepo.saveCache(applicationContext, fresh)
            val built = SingBoxConfig.build(fresh.map { it.first }, null, SplitTunnel.load(applicationContext))
            Engine.group = built.used
            Engine.delays.value = emptyMap()
            Engine.invalidIds.clear()
            Engine.autoTestRequestedAt = 0L
            Engine.standbyTestRequestedAt = 0L
            Engine.active.value = null
            Engine.mainSel = null
            Engine.alive.value = -1
            Engine.startedAt = System.currentTimeMillis()
            val checked = checkAndPrune(built.json)
            saveSession(checked)
            server?.startOrReloadService(checked, overrideOpts())
            Thread { try { Thread.sleep(2500); requestUrlTest("auto"); if (Engine.group.size > 6) requestUrlTest("standby") } catch (_: Throwable) {} }.start()
        } catch (_: Throwable) {}
    }

    /** Live speed (bytes/s) and real in-tunnel latency of every outbound in the urltest group. */
    private inner class StatsHandler : CommandClientHandler {
        override fun clearLogs() {}
        override fun connected() {}
        override fun disconnected(message: String) {}
        override fun initializeClashMode(modeList: StringIterator, currentMode: String) {}
        override fun setDefaultLogLevel(level: Int) {}
        override fun updateClashMode(newMode: String) {}
        override fun writeConnectionEvents(events: ConnectionEvents) {}
        override fun writeLogs(messageList: LogIterator) {}
        override fun writeStatus(message: StatusMessage) {
            Engine.up.value = message.getUplink()
            Engine.down.value = message.getDownlink()
            Engine.upTotal.value = message.getUplinkTotal()
            Engine.downTotal.value = message.getDownlinkTotal()
            updateNotif()
        }
        override fun writeGroups(message: OutboundGroupIterator) {
            val grp = Engine.group
            val map = HashMap<String, Int>()
            var autoSel: String? = null
            var coldSel: String? = null
            var mainSel: String? = null
            var hotAlive = 0
            var coldAlive = 0
            while (message.hasNext()) {
                val g = message.next()
                val tag = g.getTag()
                if (tag == "main") mainSel = g.getSelected()
                if (tag == "auto" || tag == "standby") {
                    if (tag == "auto") autoSel = g.getSelected() else coldSel = g.getSelected()
                    val items = g.getItems()
                    while (items.hasNext()) {
                        val item = items.next()
                        val idx = item.getTag().removePrefix("s").toIntOrNull() ?: continue
                        val srv = grp.getOrNull(idx) ?: continue
                        val d = item.getURLTestDelay()
                        val requestedAt = if (tag == "auto") Engine.autoTestRequestedAt else Engine.standbyTestRequestedAt
                        val testSettled = requestedAt > 0L && System.currentTimeMillis() - requestedAt >= 28_000L
                        if (d > 0) {
                            map[srv.id] = d
                            if (tag == "auto") hotAlive++ else coldAlive++
                        } else if (testSettled) {
                            // sing-box reports no positive delay for a failed outbound; record it explicitly.
                            map[srv.id] = -1
                        }
                    }
                }
            }
            val activeTag = when (mainSel) { null, "auto" -> autoSel; "standby" -> coldSel; else -> mainSel }
            val si = activeTag?.removePrefix("s")?.toIntOrNull()
            Engine.active.value = if (si != null) grp.getOrNull(si)?.id else null
            Engine.mainSel = mainSel
            Engine.invalidIds.forEach { map[it] = -1 }
            if (map.isNotEmpty()) Engine.delays.value = Engine.delays.value + map
            val combinedDelays = Engine.delays.value
            val fullRoundComplete = grp.isNotEmpty() && grp.all { combinedDelays.containsKey(it.id) }
            if (fullRoundComplete) Engine.alive.value = grp.count { (combinedDelays[it.id] ?: -1) > 0 }
            // Whole hot set dead but standby alive -> switch now; hot set healthy again -> come back.
            val now = System.currentTimeMillis()
            if (!Engine.speedCompareBusy.value && autoSel != null && now - Engine.startedAt > 20_000 && now - lastSwitch > 15_000) {
                if (mainSel != "standby" && hotAlive == 0 && coldAlive > 0) {
                    lastSwitch = now
                    switchMain("standby", "سرورهای اصلی قطع شدند؛ به سرور پشتیبان رفت")
                } else if (mainSel == "standby" && hotAlive >= 1) {
                    lastSwitch = now
                    switchMain("auto", "سرورهای اصلی برگشتند")
                }
            }
        }
    }

    private inner class CmdHandler : CommandServerHandler {
        override fun serviceStop() { stopEngine() }
        override fun serviceReload() {}
        override fun getSystemProxyStatus(): SystemProxyStatus {
            val s = SystemProxyStatus()
            s.available = false
            s.enabled = false
            return s
        }
        override fun setSystemProxyEnabled(enabled: Boolean) {}
        override fun writeDebugMessage(message: String) {}
    }

    private inner class Platform : PlatformInterface {
        // SAEEDVPN_CELLULAR_HANDOVER_V1: prefer the interface currently selected by the monitor.
        override fun localDNSTransport(): LocalDNSTransport = LocalResolver {
            val selected = underlying
            listOfNotNull(selected) + underlyingCandidates().filter { it != selected }
        }
        override fun usePlatformAutoDetectInterfaceControl(): Boolean = true
        override fun autoDetectInterfaceControl(fd: Int) {
            check(this@KalanVpnService.protect(fd)) { "VpnService.protect(fd) failed; refusing an unprotected tunnel socket" }
        }

        override fun openTun(options: TunOptions): Int {
            if (VpnService.prepare(this@KalanVpnService) != null) error("android: missing vpn permission")
            val b = Builder().setSession("SAEED VPN").setMtu(options.getMTU())
            val v4 = options.getInet4Address()
            while (v4.hasNext()) { val a = v4.next(); b.addAddress(a.address(), a.prefix()) }
            val v6 = options.getInet6Address()
            while (v6.hasNext()) { val a = v6.next(); b.addAddress(a.address(), a.prefix()) }
            if (options.getAutoRoute()) {
                b.addDnsServer(options.getDNSServerAddress().value)
                val r4 = options.getInet4RouteAddress()
                if (r4.hasNext()) { while (r4.hasNext()) { val a = r4.next(); b.addRoute(a.address(), a.prefix()) } }
                else if (options.getInet4Address().hasNext()) b.addRoute("0.0.0.0", 0)
                val r6 = options.getInet6RouteAddress()
                if (r6.hasNext()) { while (r6.hasNext()) { val a = r6.next(); b.addRoute(a.address(), a.prefix()) } }
                else if (options.getInet6Address().hasNext()) b.addRoute("::", 0)
                if (Build.VERSION.SDK_INT >= 33) {
                    val e4 = options.getInet4RouteExcludeAddress()
                    while (e4.hasNext()) { val a = e4.next(); b.excludeRoute(IpPrefix(InetAddress.getByName(a.address()), a.prefix())) }
                    val e6 = options.getInet6RouteExcludeAddress()
                    while (e6.hasNext()) { val a = e6.next(); b.excludeRoute(IpPrefix(InetAddress.getByName(a.address()), a.prefix())) }
                }
                val inc = options.getIncludePackage()
                while (inc.hasNext()) { try { b.addAllowedApplication(inc.next()) } catch (_: PackageManager.NameNotFoundException) {} }
                val exc = options.getExcludePackage()
                while (exc.hasNext()) { try { b.addDisallowedApplication(exc.next()) } catch (_: PackageManager.NameNotFoundException) {} }
            }
            // Preserve Android's default metering semantics. Marking the VPN unmetered here
            // would bypass Data Saver / unmetered-network policies on cellular connections.
            val pfd = b.establish() ?: error("android: the application is not prepared or is revoked")
            tun?.let { oldTuns.add(it) }
            tun = pfd
            return pfd.fd
        }

        override fun useProcFS(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
        override fun findConnectionOwner(ipProtocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int): ConnectionOwner {
            throw Exception("unsupported")
        }

        override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
            val cm = getSystemService(ConnectivityManager::class.java)
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()

            val cb = object : ConnectivityManager.NetworkCallback() {
                private val retries = java.util.concurrent.ConcurrentHashMap<Network, Int>()
                private val capabilitySnapshot = java.util.concurrent.ConcurrentHashMap<Network, NetworkCapabilities>()

                private fun scheduleRetry(network: Network) {
                    if (monitorCb !== this) return
                    val attempt = retries.compute(network) { _, old -> (old ?: 0) + 1 } ?: 1
                    if (attempt > 8) {
                        android.util.Log.w("SAEEDVPN-NET", "interface metadata unavailable after retries")
                        return
                    }
                    handler.postDelayed({ report(network) }, 200L * attempt)
                }

                private fun isPreferredPhysicalNetwork(network: Network): Boolean {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return true
                    return underlyingCandidates().firstOrNull() == network
                }

                private fun report(
                    network: Network,
                    linkPropertiesHint: LinkProperties? = null,
                    capabilitiesHint: NetworkCapabilities? = null
                ) {
                    if (monitorCb !== this) return
                    val caps = capabilitiesHint ?: capabilitySnapshot[network] ?: cm.getNetworkCapabilities(network)
                    if (caps == null ||
                        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        retries.remove(network)
                        capabilitySnapshot.remove(network)
                        return
                    }
                    if (!isPreferredPhysicalNetwork(network)) return

                    // Prefer the callback's LinkProperties snapshot. It is ordered by Android
                    // with the network callbacks and avoids the onAvailable/getLinkProperties race.
                    val lp = linkPropertiesHint ?: cm.getLinkProperties(network)
                    val name = lp?.interfaceName?.takeIf { it.isNotBlank() }
                    if (name == null) {
                        scheduleRetry(network)
                        return
                    }
                    val iface = try { JNetworkInterface.getByName(name) } catch (_: Exception) { null }
                    val index = iface?.index ?: -1
                    if (index <= 0) {
                        scheduleRetry(network)
                        return
                    }

                    retries.remove(network)
                    val changed = underlying != network
                    underlying = network
                    val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    val underlyingSet = try {
                        this@KalanVpnService.setUnderlyingNetworks(arrayOf(network))
                    } catch (_: Throwable) { false }
                    if (!underlyingSet) {
                        android.util.Log.w("SAEEDVPN-NET", "Android rejected underlying-network metadata")
                    }
                    val transport = when {
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                        else -> "other"
                    }
                    listener.updateDefaultInterface(name, index, metered, false)
                    if (changed) {
                        android.util.Log.i("SAEEDVPN-NET", "underlay changed: $transport iface=$name metered=$metered")
                        // Force a fresh in-tunnel URL test after the new physical interface is installed.
                        Engine.autoTestRequestedAt = 0L
                        Engine.standbyTestRequestedAt = 0L
                        handler.postDelayed({
                            if (Engine.status.value != Status.Disconnected) {
                                requestUrlTest("auto")
                                if (Engine.group.size > 6) requestUrlTest("standby")
                            }
                        }, 1_200L)
                    }
                }

                override fun onAvailable(network: Network) {
                    handler.post { report(network) }
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    capabilitySnapshot[network] = networkCapabilities
                    handler.post { report(network, capabilitiesHint = networkCapabilities) }
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    handler.post { report(network, linkPropertiesHint = linkProperties) }
                }

                override fun onLost(network: Network) {
                    handler.post {
                        retries.remove(network)
                        capabilitySnapshot.remove(network)
                        if (underlying == network) {
                            underlying = null
                            val replacement = underlyingCandidates().firstOrNull()
                            if (replacement != null) {
                                report(replacement)
                            } else {
                                try { this@KalanVpnService.setUnderlyingNetworks(emptyArray()) } catch (_: Throwable) {}
                                listener.updateDefaultInterface("", -1, false, false)
                                android.util.Log.w("SAEEDVPN-NET", "no physical underlay is available")
                            }
                        }
                    }
                }
            }

            monitorCb = cb
            underlyingCandidates().firstOrNull()?.let { cb.onAvailable(it) }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    cm.registerBestMatchingNetworkCallback(req, cb, handler)
                } else {
                    cm.registerNetworkCallback(req, cb)
                }
            } catch (e: Exception) {
                monitorCb = null
                android.util.Log.e("SAEEDVPN-NET", "failed to register physical network callback", e)
                throw e
            }
        }

        override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
            val cb = monitorCb ?: return
            monitorCb = null
            try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } catch (_: Throwable) {}
        }

        override fun getInterfaces(): NetworkInterfaceIterator {
            val cm = getSystemService(ConnectivityManager::class.java)
            val javaIfs = JNetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            val out = mutableListOf<NetworkInterface>()
            for (net in cm.allNetworks) {
                val lp = cm.getLinkProperties(net) ?: continue
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                val name = lp.interfaceName ?: continue
                val j = javaIfs.find { it.name == name } ?: continue
                val bi = NetworkInterface()
                bi.setName(name)
                bi.setIndex(j.index)
                try { bi.setMTU(j.mtu) } catch (_: Throwable) {}
                bi.setDNSServer(StringArray(lp.dnsServers.mapNotNull { it.hostAddress }))
                bi.setType(when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                    else -> Libbox.InterfaceTypeOther
                })
                bi.setAddresses(StringArray(j.interfaceAddresses.map { "${it.address.hostAddress?.substringBefore('%')}/${it.networkPrefixLength}" }))
                var f = 0
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) f = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
                if (j.isLoopback) f = f or OsConstants.IFF_LOOPBACK
                if (j.isPointToPoint) f = f or OsConstants.IFF_POINTOPOINT
                if (j.supportsMulticast()) f = f or OsConstants.IFF_MULTICAST
                bi.setFlags(f)
                bi.setMetered(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                out.add(bi)
            }
            return InterfaceArray(out)
        }

        override fun underNetworkExtension(): Boolean = false
        override fun includeAllNetworks(): Boolean = false
        override fun readWIFIState(): WIFIState? = null
        override fun systemCertificates(): StringIterator = StringArray(emptyList())
        override fun clearDNSCache() {}
        override fun sendNotification(notification: io.nekohasekai.libbox.Notification) {}
    }
}
