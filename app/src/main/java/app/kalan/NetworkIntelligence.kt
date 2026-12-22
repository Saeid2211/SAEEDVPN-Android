package app.kalan

import kotlin.math.max
import kotlin.math.min

/**
 * Device-local network intelligence.
 *
 * Only measurements obtained on this device are consumed. No identifiers or measurements
 * are transmitted by this class. It ranks candidates for the NEXT connection only; it never
 * changes a running sing-box selector or tunnel.
 */
object NetworkIntelligence {
    private fun clamp01(value: Double): Double = value.coerceIn(0.0, 1.0)

    private fun normalizedSpeed(mbps: Double, ceiling: Double): Double =
        if (mbps.isFinite() && mbps > 0.0) clamp01(mbps / ceiling) else 0.0

    private fun protocolPreference(server: Server): Double {
        val raw = server.raw.lowercase()
        return when {
            server.protocol == "VLESS" && raw.contains("security=reality") -> 1.0
            server.protocol == "Trojan" || raw.contains("security=tls") -> 0.75
            server.protocol == "Hysteria2" -> 0.65
            server.protocol == "VMess" -> 0.45
            server.protocol == "Shadowsocks" -> 0.35
            else -> 0.25
        }
    }

    /**
     * Ranks a candidate pool from real backend quality plus this phone's network-specific
     * observations. A negative local latency is a measured failure; zero means not measured.
     */
    fun rank(
        candidates: List<Server>,
        profile: Profile,
        localLatencyMs: Map<String, Int>,
        localSpeedMbps: Map<String, Double>,
        backendScores: Map<String, Int>,
        backendMetrics: Map<String, Metric>,
        operatorBaselineMbps: Double = 0.0,
        limit: Int = 12
    ): List<Server> {
        if (candidates.isEmpty() || limit <= 0) return emptyList()

        val unique = candidates.distinctBy { it.id }
        // -1 is an observed failure; zero/null means this protocol was not locally probeable.
        // If every candidate failed, return no candidates instead of resurrecting dead entries.
        val source = unique.filter { localLatencyMs[it.id] != -1 }
        if (source.isEmpty()) return emptyList()

        fun score(server: Server): Double {
            val metric = backendMetrics[server.id]
            val backend = (backendScores[server.id] ?: 50).coerceIn(0, 100) / 100.0
            val localMs = localLatencyMs[server.id] ?: 0
            val latency = when {
                localMs > 0 -> clamp01(1.0 - (localMs - 80.0) / 1420.0)
                metric != null && metric.ping > 0 -> clamp01(1.0 - (metric.ping - 80.0) / 1420.0)
                else -> 0.35
            }
            val localSpeed = localSpeedMbps[server.id] ?: 0.0
            val baseline = operatorBaselineMbps.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            // Speed is the fraction of this phone's direct-network baseline achieved by this tunnel.
            // Backend throughput and fixed global ceilings are deliberately not substitutes.
            val speed = if (baseline > 0.0 && localSpeed.isFinite() && localSpeed > 0.0)
                normalizedSpeed(localSpeed, baseline) else 0.0
            val loss = metric?.loss?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.25
            val uptime = metric?.uptime?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.75
            val stability = clamp01((1.0 - loss) * 0.65 + uptime * 0.35)
            val protocol = protocolPreference(server)

            return when (profile) {
                Profile.SPEED -> backend * 0.15 + latency * 0.10 + speed * 0.55 + stability * 0.10 + protocol * 0.10
                Profile.LATENCY -> backend * 0.15 + latency * 0.50 + speed * 0.10 + stability * 0.15 + protocol * 0.10
                Profile.STEALTH -> backend * 0.20 + latency * 0.15 + speed * 0.10 + stability * 0.15 + protocol * 0.40
                Profile.BALANCED -> backend * 0.30 + latency * 0.20 + speed * 0.20 + stability * 0.20 + protocol * 0.10
            }
        }

        val sorted = source.sortedWith(
            compareByDescending<Server> { score(it) }
                .thenBy { localLatencyMs[it.id]?.takeIf { ms -> ms > 0 } ?: Int.MAX_VALUE }
                .thenBy { it.id }
        )

        // First pass: avoid filling the primary set with one protocol or one host.
        val selected = mutableListOf<Server>()
        val protocolCounts = mutableMapOf<String, Int>()
        val hostCounts = mutableMapOf<String, Int>()
        for (server in sorted) {
            if (selected.size >= limit) break
            val protocolCount = protocolCounts[server.protocol] ?: 0
            val hostCount = hostCounts[server.host.lowercase()] ?: 0
            if (protocolCount >= 3 || hostCount >= 2) continue
            selected += server
            protocolCounts[server.protocol] = protocolCount + 1
            hostCounts[server.host.lowercase()] = hostCount + 1
        }

        // Second pass relaxes diversity limits only if needed; it never duplicates a server.
        if (selected.size < min(limit, sorted.size)) {
            val selectedIds = selected.mapTo(mutableSetOf()) { it.id }
            sorted.asSequence().filter { it.id !in selectedIds }
                .take(limit - selected.size).forEach(selected::add)
        }
        return selected
    }
}
