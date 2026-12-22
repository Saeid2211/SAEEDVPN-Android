package app.kalan

import java.net.HttpURLConnection
import java.net.URL

/** Verifies actual HTTPS data-plane traffic through the established TUN. */
object TunnelVerifier {
    data class Result(val success: Boolean, val detail: String, val elapsedMs: Int = 0)

    private val endpoints = listOf(
        "https://www.cloudflare.com/cdn-cgi/trace" to 204,
        "https://www.google.com/generate_204" to 204,
        "https://www.msftconnecttest.com/connecttest.txt" to 200
    )

    @Volatile
    var lastDetail: String = "هنوز آزمون HTTPS اجرا نشده"
        private set

    fun check(timeoutMs: Int = 2500): Boolean = checkDetailed(timeoutMs).success

    /** Tries independent providers and records sanitized per-host failure causes. */
    fun checkDetailed(timeoutMs: Int = 1800): Result {
        val failures = mutableListOf<String>()
        for ((address, expected) in endpoints) {
            var connection: HttpURLConnection? = null
            val host = try { URL(address).host } catch (_: Exception) { "endpoint" }
            val startedAt = System.nanoTime()
            try {
                connection = URL(address).openConnection() as HttpURLConnection
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("Cache-Control", "no-cache, no-store")
                connection.setRequestProperty("Connection", "close")
                connection.setRequestProperty("User-Agent", "SaeedVPN/1.0")
                val code = connection.responseCode
                if (code in 200..499 && code != 407) {
                    lastDetail = "$host: HTTPS OK ($code)"
                    val elapsed = ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(1L).toInt()
                    return Result(true, lastDetail, elapsed)
                }
                failures += "$host: HTTP $code"
            } catch (e: Exception) {
                val kind = e.javaClass.simpleName.ifBlank { "NetworkException" }
                failures += "$host: $kind"
            } finally {
                try { connection?.disconnect() } catch (_: Throwable) {}
            }
        }
        val detail = failures.joinToString(" | ").take(320).ifBlank { "هیچ پاسخ HTTPS دریافت نشد" }
        lastDetail = detail
        return Result(false, detail)
    }
}
