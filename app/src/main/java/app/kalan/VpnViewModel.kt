package app.kalan

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

const val AUTO_ID = "AUTO"

/** Which servers the automatic mode is allowed to choose from. */
enum class Profile(val label: String) {
    BALANCED("متعادل"), SPEED("سرعت"), LATENCY("کم‌تأخیر"), STEALTH("پنهان‌کاری")
}

enum class Status { Disconnected, Connecting, Connected }
class VpnViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("kalan", 0)
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val physicalNetworkRequest = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .build()
    @Volatile private var networkRefreshJob: Job? = null
    private val physicalNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = schedulePhysicalNetworkRefresh()
        override fun onLost(network: Network) = schedulePhysicalNetworkRefresh()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = schedulePhysicalNetworkRefresh()
        override fun onLinkPropertiesChanged(network: Network, props: android.net.LinkProperties) = schedulePhysicalNetworkRefresh()
    }
    @Volatile private var operatorSpeedNetworkKey: String? = null
    private val backend = GoBackend(app)
    private val tunnel = KTunnel()
    @Volatile private var wireGuardJob: Job? = null

    // Declared before init{} on purpose: init uses them.
    val candFlow = MutableStateFlow<List<Server>>(emptyList())
    private var cand: List<Server> = emptyList()
        set(v) { field = v; candFlow.value = v }
    private var lastRank = 0L

    val servers = MutableStateFlow(loadServers())
    val pings = MutableStateFlow<Map<String, Int>>(emptyMap())
    val pinging = MutableStateFlow(false)
    val selectedId = MutableStateFlow<String?>(prefs.getString("sel", AUTO_ID) ?: AUTO_ID)
    val country = MutableStateFlow(prefs.getString("country", "POOL") ?: "POOL")
    val status = MutableStateFlow(Status.Disconnected)
    val error = MutableStateFlow<String?>(null)
    val since = MutableStateFlow(0L)

    val pool = MutableStateFlow<List<Server>>(emptyList())
    val backup = MutableStateFlow<List<Server>>(emptyList())
    val poolBusy = MutableStateFlow(false)

    /** ids whose latency was measured through a real proxy (backend or in-tunnel test); everything else is only a TCP ping. */
    val poolSource = MutableStateFlow("")
    /** server id -> ms measured FROM THIS PHONE's network (TCP+TLS handshake); -1 blocked, 0 not probeable. Operator-specific. */
    val localMs = MutableStateFlow<Map<String, Int>>(emptyMap())
    val profile = MutableStateFlow(try { Profile.valueOf(prefs.getString("profile", "BALANCED") ?: "BALANCED") } catch (_: Exception) { Profile.BALANCED })
    val announce = MutableStateFlow<Announce?>(null)
    val exitCountries = MutableStateFlow<Map<String, String>>(emptyMap())
    val pendingLink = MutableStateFlow<String?>(null)
    val diag = MutableStateFlow<List<Check>?>(null)
    val diagTitle = MutableStateFlow("")
    val diagBusy = MutableStateFlow(false)
    val real = MutableStateFlow<Set<String>>(emptySet())
    val scores = MutableStateFlow<Map<String, Int>>(emptyMap())
    val speedResult = MutableStateFlow<String?>(null)
    val speedBusy = MutableStateFlow(false)

    init {
        // SAEEDVPN_OPERATOR_RELATIVE_REAL_SPEED_V2
        loadOperatorSpeedCache()
        registerPhysicalNetworkMonitor()
        refreshPings(); loadPoolCache(); localProbeAndRank(); refreshPool(); PoolRepo.schedule(getApplication())
        viewModelScope.launch { Engine.status.collect { status.value = it } }
        viewModelScope.launch { Engine.error.collect { if (it != null) { error.value = it; Engine.error.value = null } } }
        viewModelScope.launch { Engine.since.collect { if (it > 0) since.value = it } }
        viewModelScope.launch { Engine.delays.collect { onDelays(it) } }
    }

    private fun applyPool(all: List<Pair<Server, Int>>) {
        pings.value = pings.value + all.associate { it.first.id to it.second }
        pool.value = all.take(ACTIVE_POOL_SIZE).map { it.first }
        backup.value = all.drop(ACTIVE_POOL_SIZE).take(WARM_STANDBY_SIZE).map { it.first }
    }

    private fun loadPoolCache() {
        val all = PoolRepo.loadCache(getApplication()).take(MAX_POOL_SIZE)
        cand = all.map { it.first }
        applyPool(all)
        if (PoolRepo.verified) {
            real.value = real.value + all.map { it.first.id }
            scores.value = PoolRepo.scores
            exitCountries.value = PoolRepo.countries
            poolSource.value = "verified"
        }
    }

    /** Only positive sing-box URL-test results are eligible for the active pool. */
    private fun onDelays(m: Map<String, Int>) {
        if (m.isEmpty()) return
        // Engine.delays contains only sing-box urltest outcomes. pings may also contain
        // preliminary TCP/TLS measurements and must never be treated as proof of a working proxy.
        val tested = Engine.delays.value
        if (tested.isEmpty()) return
        pings.value = pings.value + tested
        real.value = real.value + tested.keys

        val now = System.currentTimeMillis()
        val roundComplete = Engine.group.isNotEmpty() && Engine.group.all { tested.containsKey(it.id) }
        val settled = Engine.group.size == 1 || now - Engine.startedAt >= 28_000L
        if (!roundComplete || !settled || now - lastRank < 20_000L) return

        lastRank = now
        val live = Engine.group
            .filter { (tested[it.id] ?: -1) > 0 }
            .sortedBy { tested[it.id] ?: Int.MAX_VALUE }
        val selected = live.take(MAX_POOL_SIZE).map { it to (tested[it.id] ?: 0) }

        if (selected.isNotEmpty()) {
            // A partial fresh set is valid: never pad it with failed or merely TCP-reachable nodes.
            cand = selected.map { it.first }
            applyPool(selected)
            real.value = real.value + selected.map { it.first.id }
            PoolRepo.saveCache(getApplication(), selected)
            poolSource.value = if (PoolRepo.verified) "verified · phone-tested" else "phone-tested"
            val selectedIdNow = selectedId.value
            if (selectedIdNow != AUTO_ID && Engine.group.any { it.id == selectedIdNow && (tested[it.id] ?: -1) <= 0 }) {
                selectedId.value = AUTO_ID
                prefs.edit().putString("sel", AUTO_ID).apply()
            }
        } else {
            // Keep the last verified pool after a temporary probe failure.
            error.value = "آزمون فعلی HTTPS ناموفق بود؛ فهرست قبلی حفظ شد و دوباره تلاش می‌شود."
        }
    }

    /** Refreshes the free-server pool (all repositories + mirrors + disk fallback). */
    fun refreshPool(reportEmpty: Boolean = false) {
        if (poolBusy.value) return
        poolBusy.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val best = PoolRepo.refresh(getApplication(), netIfVpn()).take(MAX_POOL_SIZE)
                poolSource.value = PoolRepo.source
                announce.value = BackendClient.announce
                exitCountries.value = PoolRepo.countries
                if (best.isNotEmpty()) {
                    // A fresh raw config must be retested; discard stale phone-test failures for these ids.
                    val refreshedIds = best.map { it.first.id }.toSet()
                    real.value = (real.value - refreshedIds) + if (PoolRepo.verified) refreshedIds else emptySet()
                    pings.value = pings.value - refreshedIds
                    // A reused config ID may have a stale dead URL-test verdict from a prior refresh.
                    Engine.delays.value = Engine.delays.value - refreshedIds
                    // Updating visible candidates never mutates Engine.group or reloads the active tunnel.
                    cand = best.map { it.first }
                    scores.value = PoolRepo.scores
                    applyPool(best)
                    PoolRepo.saveCache(getApplication(), best)
                    Notifier.show(getApplication(), best.take(6))
                    localProbeAndRank()
                } else if (reportEmpty) {
                    // Keep only candidates already proven by a real URL test; discard untested stale TCP candidates.
                    val proven = (pool.value + backup.value).distinctBy { it.id }
                        .filter { it.id in real.value && (pings.value[it.id] ?: -1) > 0 }
                        .map { it to (pings.value[it.id] ?: 0) }
                    if (proven.isNotEmpty()) {
                        cand = proven.map { it.first }
                        applyPool(proven)
                    } else {
                        // Keep the previous verified pool on temporary refresh failure.
                    }
                    error.value = when (PoolRepo.source) {
                        "not_configured" -> "تازه‌سازی: بک‌اند امضاشده هنوز پیکربندی نشده است؛ سرورهای عمومی فقط پس از آزمون واقعی قابل قبول‌اند."
                        "unreachable" -> "منبع تازه در دسترس نبود؛ فقط سرورهایی نگه داشته شدند که قبلاً از داخل تونل تأیید شده‌اند."
                        else -> "هیچ سرور تازه و قابل‌آزمایشی دریافت نشد؛ سرورهای تأییدنشده حذف شدند."
                    }
                }
            } catch (e: Exception) {
                if (reportEmpty) error.value = "تازه‌سازی ناموفق بود: ${e.javaClass.simpleName}"
            } finally {
                poolBusy.value = false
            }
        }
    }

    private fun loadServers(): List<Server> {
        val list = mutableListOf<Server>()
        try {
            val a = JSONArray(getApplication<Application>().assets.open("servers.json").bufferedReader().readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                LinkParser.parse(o.getString("country"), o.getString("link"), o.optString("name").ifBlank { null })?.let(list::add)
            }
        } catch (_: Exception) {}
        try {
            val a = JSONArray(prefs.getString("user", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                LinkParser.parse(o.getString("c"), o.getString("l"))?.let(list::add)
            }
        } catch (_: Exception) {}
        return list.distinctBy { it.id }
    }

    fun addServer(c: String, link: String) {
        val s = LinkParser.parse(c, link) ?: run { error.value = "لینک یا کانفیگ نامعتبر است"; return }
        if (servers.value.any { it.id == s.id }) { error.value = "این سرور قبلاً اضافه شده"; return }
        val a = JSONArray(prefs.getString("user", "[]")).put(JSONObject().put("c", c).put("l", link.trim()))
        prefs.edit().putString("user", a.toString()).apply()
        servers.value = servers.value + s
        refreshPings()
    }

    /** Opt-in (or opt-out) of raw, untested public lists. Turning it off wipes the untested pool from memory. */
    fun setUntested(on: Boolean) {
        PoolRepo.setAllowUntested(getApplication(), on)
        if (!on) {
            cand = emptyList(); pool.value = emptyList(); backup.value = emptyList()
            real.value = emptySet(); scores.value = emptyMap()
            if (selectedId.value != AUTO_ID && (servers.value).none { it.id == selectedId.value }) select(AUTO_ID)
        }
        refreshPool()
    }

    fun setCountry(c: String) { country.value = c; prefs.edit().putString("country", c).apply() }
    fun select(id: String) { if (status.value == Status.Disconnected) { selectedId.value = id; prefs.edit().putString("sel", id).apply() } }
    fun dismissError() { error.value = null }
    fun fail(m: String) { error.value = m }

    fun refreshPings() {
        if (pinging.value) return
        pinging.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val sem = Semaphore(7)
            val res = servers.value.map { s -> async { sem.withPermit { s.id to ping(s) } } }.awaitAll().toMap()
            pings.value = pings.value + res
            pinging.value = false
        }
    }

    /** While the VPN is up, measure on the real network instead of through our own tunnel. */
    // Always use an explicit physical network for direct probes and backend HTTPS.
    private fun netIfVpn() = PoolRepo.underlying(getApplication())

    // SAEEDVPN_VIEWMODEL_NETWORK_REFRESH_V1
    private fun registerPhysicalNetworkMonitor() {
        try {
            connectivity.registerNetworkCallback(physicalNetworkRequest, physicalNetworkCallback)
        } catch (_: Exception) {
            // Pool refresh still has a best-effort ConnectivityManager fallback.
        }
    }

    private fun schedulePhysicalNetworkRefresh() {
        networkRefreshJob?.cancel()
        networkRefreshJob = viewModelScope.launch(Dispatchers.IO) {
            delay(700L) // let Android finish publishing the new physical network and LinkProperties
            val app = getApplication<Application>()
            val newKey = NetProbe.networkKey(app)
            if (newKey == operatorSpeedNetworkKey) return@launch

            operatorSpeedNetworkKey = newKey
            localMs.value = NetProbe.load(app, newKey).orEmpty()
            Engine.speedByServer.value = emptyMap()
            Engine.operatorSpeedMbps.value = 0.0
            Engine.speedCompareDone.value = false
            Engine.speedCompareMessage.value = "شبکه تغییر کرد؛ آزمون‌ها و رتبه‌بندی با اتصال جدید دوباره انجام می‌شوند."

            if (Engine.status.value == Status.Disconnected) Engine.delays.value = emptyMap()
            if (newKey != "none" && newKey != "unknown") {
                refreshPool()
                localProbeAndRank()
            }
        }
    }

    private fun ping(s: Server): Int = PoolRepo.ping(s, 2000, netIfVpn())

    fun connect() {
        val id = selectedId.value ?: AUTO_ID
        val chosen = if (id == AUTO_ID) null else (servers.value + pool.value + backup.value + cand).firstOrNull { it.id == id }
        if (id != AUTO_ID && chosen == null) { error.value = "اول یک سرور انتخاب کنید"; return }
        if (chosen != null && chosen.protocol == "WireGuard") { connectWireGuard(chosen); return }

        val poolSet = (pool.value + backup.value + cand).distinctBy { it.id }
        val fallbacks = if (poolSet.isNotEmpty()) pickByProfile(poolSet)
            else pickByProfile(servers.value.filter { it.protocol != "WireGuard" })
        // A manually selected server is tried first, but the hot/standby groups remain available for failover.
        val group: List<Server> = (listOfNotNull(chosen) + fallbacks)
            .distinctBy { serverEndpointKey(it) }.take(MAX_POOL_SIZE)
        if (group.isEmpty()) { error.value = "هیچ کانفیگ سازگاری برای اتصال وجود ندارد؛ استخر را تازه‌سازی کنید"; return }

        val built = try { SingBoxConfig.build(group, chosen?.id, SplitTunnel.load(getApplication())) } catch (e: Exception) { error.value = "ساخت کانفیگ ناموفق: ${e.message}"; return }
        Engine.group = built.used
        Engine.delays.value = emptyMap()
        Engine.active.value = null
        Engine.wireGuardSession = false
        status.value = Status.Connecting
        val i = Intent(getApplication(), KalanVpnService::class.java)
            .setAction(KalanVpnService.ACTION_START).putExtra(KalanVpnService.EXTRA_CONFIG, built.json)
        ContextCompat.startForegroundService(getApplication(), i)
    }

    private fun diversify(l: List<Server>, size: Int = 6): List<Server> {
        val head = mutableListOf<Server>()
        val perProto = HashMap<String, Int>()
        for (s in l) {
            if (head.size >= size) break
            val n = perProto.getOrDefault(s.protocol, 0)
            if (n < 3) { head.add(s); perProto[s.protocol] = n + 1 }
        }
        return head + l.filter { it !in head }
    }

    // SAEEDVPN_12_PRINCIPLES_V3: operator-aware, privacy-preserving ranking integration.
    /**
     * Re-orders only the next-connection candidate set using this network's measurements,
     * signed backend quality and measured tunnel throughput. A running tunnel is never shuffled.
     */
    private fun rankForThisNetwork(res: Map<String, Int>) {
        if (res.isEmpty()) return
        localMs.value = res
        val currentNetworkKey = NetProbe.networkKey(getApplication())
        if (operatorSpeedNetworkKey != currentNetworkKey) {
            // A Wi-Fi/cellular change invalidates in-memory speed comparisons from the old network.
            operatorSpeedNetworkKey = currentNetworkKey
            Engine.speedByServer.value = emptyMap()
            Engine.operatorSpeedMbps.value = 0.0
            Engine.speedCompareDone.value = false
        }
        val show = res.filter { it.value > 0 && it.key !in real.value }
        if (show.isNotEmpty()) pings.value = pings.value + show
        if (Engine.status.value != Status.Disconnected) return
        val all = (pool.value + backup.value + cand).distinctBy { it.id }
        if (all.size < 2) return
        val reachable = all.filter { res[it.id] != -1 }
        if (reachable.isEmpty()) return
        val ranked = NetworkIntelligence.rank(
            candidates = reachable,
            profile = profile.value,
            localLatencyMs = res,
            localSpeedMbps = Engine.speedByServer.value,
            backendScores = PoolRepo.scores,
            backendMetrics = PoolRepo.metrics,
            operatorBaselineMbps = Engine.operatorSpeedMbps.value,
            limit = MAX_POOL_SIZE
        )
        if (ranked.isEmpty()) return
        cand = ranked
        pool.value = ranked.take(ACTIVE_POOL_SIZE)
        backup.value = ranked.drop(ACTIVE_POOL_SIZE).take(WARM_STANDBY_SIZE)
    }

    /** On every app start: show the cached ranking for this network instantly, then re-probe from the phone itself. */
    fun localProbeAndRank() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val app = getApplication<Application>()
                val key = NetProbe.networkKey(app)
                NetProbe.load(app, key)?.let { rankForThisNetwork(it) }
                val all = (pool.value + backup.value + cand)
                    .distinctBy { serverEndpointKey(it) }.take(MAX_POOL_SIZE)
                if (all.isEmpty()) return@launch
                val res = NetProbe.probe(all, netIfVpn())
                NetProbe.save(app, key, res)
                rankForThisNetwork(res)
            } catch (_: Exception) {}
        }
    }

    fun setProfile(p: Profile) { profile.value = p; prefs.edit().putString("profile", p.name).apply() }

    private fun isStealth(s: Server) = s.raw.contains("security=reality") || s.raw.contains("security=tls") || s.protocol == "Trojan"

    /**
     * Profile-aware ranking combines signed backend measurements with phone-local latency
     * and measured throughput. The sing-box URL-test remains the final live selector.
     */
    private fun pickByProfile(all: List<Server>): List<Server> {
        val candidates = if (profile.value == Profile.STEALTH) {
            val stealth = all.filter { isStealth(it) }
            if (stealth.size >= 3) stealth else all
        } else all
        val ranked = NetworkIntelligence.rank(
            candidates = candidates,
            profile = profile.value,
            localLatencyMs = localMs.value,
            localSpeedMbps = Engine.speedByServer.value,
            backendScores = PoolRepo.scores,
            backendMetrics = PoolRepo.metrics,
            operatorBaselineMbps = Engine.operatorSpeedMbps.value,
            limit = MAX_POOL_SIZE
        )
        return if (profile.value == Profile.SPEED || profile.value == Profile.LATENCY) ranked.take(ACTIVE_POOL_SIZE) else ranked
    }

    fun runDiagnostics(leak: Boolean) {
        if (diagBusy.value) return
        diagBusy.value = true
        diagTitle.value = if (leak) "تست نشت" else "عیب‌یابی اتصال"
        diag.value = emptyList()
        viewModelScope.launch(Dispatchers.IO) {
            diag.value = try { if (leak) Diagnostics.leakTest(getApplication()) else Diagnostics.run(getApplication()) }
            catch (e: Exception) { listOf(Check("خطا", false, e.message ?: "نامشخص")) }
            diagBusy.value = false
        }
    }

    fun exportPool(): File? = BackendClient.exportPool(getApplication())

    fun importPool(text: String) {
        val err = BackendClient.importPool(getApplication(), text)
        error.value = err ?: "استخر امضاشده با موفقیت وارد شد"
        if (err == null) refreshPool()
    }

    /** Apply Android per-app routing to WireGuard's own Interface configuration.
     *  The WireGuard tunnel library maps these keys to Builder.addAllowed/DisallowedApplication.
     */
    private fun withWireGuardSplitTunnel(raw: String): String {
        val split = SplitTunnel.load(getApplication())
        if (split.mode == "off") return raw
        val key = if (split.mode == "include") "IncludedApplications" else "ExcludedApplications"
        val other = if (split.mode == "include") "ExcludedApplications" else "IncludedApplications"
        val packages = (if (split.mode == "include") split.packages + getApplication<Application>().packageName
                        else split.packages - getApplication<Application>().packageName)
            .filter { it.matches(Regex("^[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+$")) }
            .distinct().sorted()
        if (split.mode == "include" && packages.isEmpty())
            throw IllegalStateException("فهرست برنامه‌های مجاز برای تونل خالی است")
        if (!raw.contains(Regex("(?im)^\\s*\\[Interface]\\s*$")))
            throw IllegalArgumentException("بخش [Interface] در کانفیگ WireGuard پیدا نشد")
        val lines = raw.lineSequence().filterNot {
            it.trim().substringBefore('=').trim().equals(key, true) ||
                it.trim().substringBefore('=').trim().equals(other, true)
        }.toMutableList()
        val header = lines.indexOfFirst { it.trim().equals("[Interface]", true) }
        if (header < 0) throw IllegalArgumentException("بخش [Interface] در کانفیگ WireGuard نامعتبر است")
        lines.add(header + 1, "$key = ${packages.joinToString(", ")}")
        return lines.joinToString("\n")
    }

    private fun connectWireGuard(s: Server) {
        wireGuardJob?.cancel()
        Engine.wireGuardSession = true
        Engine.status.value = Status.Connecting
        Engine.since.value = 0L
        Engine.error.value = null
        status.value = Status.Connecting
        wireGuardJob = viewModelScope.launch(Dispatchers.IO) {
            var raised = false
            try {
                val wgConfig = withWireGuardSplitTunnel(s.raw)
                backend.setState(tunnel, Tunnel.State.UP, Config.parse(ByteArrayInputStream(wgConfig.toByteArray())))
                raised = true
                ensureActive() // setState is blocking; observe cancellation immediately after it returns.
                val deadline = android.os.SystemClock.elapsedRealtime() + 20_000L
                var working = false
                while (android.os.SystemClock.elapsedRealtime() < deadline) {
                    ensureActive()
                    if (TunnelVerifier.check(getApplication())) { working = true; break }
                    delay(1200)
                }
                ensureActive()
                if (!working) throw IllegalStateException("تونل WireGuard بالا آمد، اما عبور واقعی HTTPS تأیید نشد")
                since.value = System.currentTimeMillis()
                Engine.since.value = since.value
                Engine.status.value = Status.Connected
                status.value = Status.Connected
            } catch (e: CancellationException) {
                if (raised) try { backend.setState(tunnel, Tunnel.State.DOWN, null) } catch (_: Exception) {}
                Engine.wireGuardSession = false
                Engine.status.value = Status.Disconnected
                Engine.since.value = 0L
                status.value = Status.Disconnected
                throw e
            } catch (e: Exception) {
                if (raised) try { backend.setState(tunnel, Tunnel.State.DOWN, null) } catch (_: Exception) {}
                Engine.wireGuardSession = false
                Engine.status.value = Status.Disconnected
                Engine.since.value = 0L
                error.value = "اتصال ناموفق: ${e.message ?: "خطای نامشخص"}"
                status.value = Status.Disconnected
            }
        }
    }

    fun disconnect() {
        if (Engine.wireGuardSession) {
            wireGuardJob?.cancel()
            wireGuardJob = null
            viewModelScope.launch(Dispatchers.IO) {
                try { backend.setState(tunnel, Tunnel.State.DOWN, null) } catch (_: Exception) {}
                Engine.wireGuardSession = false
                Engine.status.value = Status.Disconnected
                Engine.since.value = 0L
                status.value = Status.Disconnected
            }
            return
        }
        if (Engine.status.value != Status.Disconnected) {
            getApplication<Application>().startService(Intent(getApplication(), KalanVpnService::class.java).setAction(KalanVpnService.ACTION_STOP))
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try { backend.setState(tunnel, Tunnel.State.DOWN, null) } catch (_: Exception) {}
            Engine.status.value = Status.Disconnected
            status.value = Status.Disconnected
        }
    }

    private fun loadOperatorSpeedCache() {
        try {
            val key = NetProbe.networkKey(getApplication())
            operatorSpeedNetworkKey = key
            val raw = prefs.getString("operator_speed_${key}", null) ?: return
            val report = JSONObject(raw)
            if (System.currentTimeMillis() - report.optLong("time") > 30 * 60_000L) return
            val baseline = report.optDouble("baseline_mbps", 0.0)
            if (baseline <= 0.0) return
            val speedObject = report.optJSONObject("speeds_mbps") ?: return
            val values = speedObject.keys().asSequence()
                .associateWith { speedObject.optDouble(it, 0.0) }
                .filterValues { it > 0.0 }
            Engine.operatorSpeedMbps.value = baseline
            Engine.speedByServer.value = values
            Engine.speedCompareDone.value = values.isNotEmpty()
            Engine.speedCompareMessage.value = "نتیجه آزمون واقعی همین شبکه · اعتبار حداکثر ۳۰ دقیقه"
        } catch (_: Exception) {}
    }

    /** Remove old measurements before loading a refreshed candidate pool. */
    fun clearOperatorSpeedResults() {
        try {
            val key = NetProbe.networkKey(getApplication())
            operatorSpeedNetworkKey = key
            prefs.edit().remove("operator_speed_${key}").apply()
        } catch (_: Exception) {}
        Engine.speedByServer.value = emptyMap()
        Engine.operatorSpeedMbps.value = 0.0
        Engine.speedCompareDone.value = false
        Engine.speedCompareMessage.value = null
    }

    /** Compare every exact sing-box outbound against direct throughput on this phone's current carrier/network. */
    fun compareSpeedWithOperator() {
        if (Engine.speedCompareBusy.value) return
        if (status.value != Status.Connected) {
            error.value = "برای سنجش سرعت هر سرور، ابتدا VPN را در حالت خودکار متصل کنید"
            return
        }
        if (Engine.wireGuardSession) {
            error.value = "مقایسه چندسروری برای WireGuard پشتیبانی نمی‌شود؛ از استخر خودکار sing-box استفاده کنید"
            return
        }
        if (Engine.group.size < 2) {
            error.value = "کمتر از دو سرور در گروه اتصال است؛ ابتدا استخر را تازه‌سازی و با حالت خودکار وصل شوید"
            return
        }
        Engine.speedCompareDone.value = false
        Engine.speedByServer.value = emptyMap()
        Engine.operatorSpeedMbps.value = 0.0
        Engine.speedCompareMessage.value = "آماده‌سازی سنجش مستقیم اپراتور و تک‌تک سرورها…"
        val intent = Intent(getApplication(), KalanVpnService::class.java)
            .setAction(KalanVpnService.ACTION_COMPARE_SPEED)
        try {
            ContextCompat.startForegroundService(getApplication(), intent)
        } catch (e: Exception) {
            error.value = "شروع سنجش سرعت ناموفق بود: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** Real download speed measured through the currently selected tunnel. */
    fun speedTest() {
        if (speedBusy.value || status.value != Status.Connected) return
        speedBusy.value = true
        speedResult.value = null
        viewModelScope.launch(Dispatchers.IO) {
            var c: HttpURLConnection? = null
            try {
                c = URL("https://speed.cloudflare.com/__down?bytes=12000000").openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 8000
                c.instanceFollowRedirects = false
                c.setRequestProperty("Cache-Control", "no-cache")
                c.setRequestProperty("User-Agent", "SaeedVPN/1.0")
                val code = c.responseCode
                if (code !in 200..299) throw IllegalStateException("HTTP $code")
                val t0 = System.nanoTime()
                var total = 0L
                c.inputStream.use { inp ->
                    val buf = ByteArray(64 * 1024)
                    while (total < 12_000_000L) {
                        val n = inp.read(buf, 0, minOf(buf.size.toLong(), 12_000_000L - total).toInt())
                        if (n < 0) break
                        if (n == 0) continue
                        total += n
                    }
                }
                val sec = (System.nanoTime() - t0) / 1e9
                if (total < 256 * 1024 || sec <= 0.05) throw IllegalStateException("داده کافی دریافت نشد")
                speedResult.value = "%.1f Mbps".format(total * 8 / sec / 1e6)
            } catch (e: Exception) {
                speedResult.value = "تست ناموفق: ${e.message ?: "اتصال ناپایدار"}"
            } finally {
                try { c?.disconnect() } catch (_: Throwable) {}
                speedBusy.value = false
            }
        }
    }


    override fun onCleared() {
        networkRefreshJob?.cancel()
        try { connectivity.unregisterNetworkCallback(physicalNetworkCallback) } catch (_: Exception) {}
        super.onCleared()
    }
}
