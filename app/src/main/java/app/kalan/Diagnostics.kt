package app.kalan

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.io.ByteArrayOutputStream

class Check(val name: String, val ok: Boolean, val detail: String)

/** "Why can't I connect?" and "is anything leaking?" — plain, honest checks, each independent. */
object Diagnostics {
    private fun open(url: String, net: Network?, timeoutMs: Int = 6000): HttpURLConnection {
        val u = URL(url)
        val c = (net?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs; c.instanceFollowRedirects = false
        return c
    }

    private fun response(url: String, net: Network?, timeoutMs: Int = 6000, maxBytes: Int = 64 * 1024): Triple<Int, Long, ByteArray>? {
        var c: HttpURLConnection? = null
        return try {
            c = open(url, net, timeoutMs)
            val code = c.responseCode
            val date = c.date
            val stream = if (code in 200..399) c.inputStream else c.errorStream
            val body = if (stream != null) stream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                var total = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) throw IllegalStateException("response too large")
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            } else ByteArray(0)
            Triple(code, date, body)
        } catch (_: Exception) {
            null
        } finally {
            try { c?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun trace(url: String, net: Network?, timeoutMs: Int = 8000): Map<String, String>? {
        val result = response(url, net, timeoutMs, 32 * 1024) ?: return null
        if (result.first !in 200..299) return null
        return result.third.toString(Charsets.UTF_8).lineSequence()
            .mapNotNull { line -> line.split("=", limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }
            .toMap()
    }

    private fun connectivityProbe(net: Network): Pair<Boolean, Long> {
        val endpoints = listOf(
            "https://cp.cloudflare.com/generate_204" to 204,
            "https://www.google.com/generate_204" to 204,
            "https://www.msftconnecttest.com/connecttest.txt" to 200
        )
        var lastDate = 0L
        for ((url, expected) in endpoints) {
            val result = response(url, net, 5000, 4096) ?: continue
            lastDate = maxOf(lastDate, result.second)
            if (result.first == expected && (expected != 200 || result.third.toString(Charsets.UTF_8).contains("Microsoft Connect Test", true)))
                return true to lastDate
        }
        return false to lastDate
    }

    /** Connectivity problems, before or without a VPN. */
    suspend fun run(ctx: Context): List<Check> = withContext(Dispatchers.IO) {
        val out = mutableListOf<Check>()
        val under = PoolRepo.underlying(ctx)
        out += Check("اینترنت واقعی (بدون VPN)", under != null, if (under != null) "شبکه فعال است" else "هیچ شبکه اینترنتی فعالی پیدا نشد")
        if (under == null) return@withContext out
        out += try {
            val a = under.getAllByName("www.google.com")
            Check("DNS", a.isNotEmpty(), "${a.size} آدرس پیدا شد")
        } catch (e: Exception) { Check("DNS", false, "حل نام شکست خورد (${e.javaClass.simpleName})") }
        val (httpsOk, date) = connectivityProbe(under)
        out += Check("پرتال ورود / HTTPS", httpsOk,
            if (httpsOk) "حداقل یکی از سه سرویس مستقل پاسخ معتبر داد" else "هیچ‌یک از سه مقصد مستقل پاسخ معتبر نداد؛ احتمال پرتال ورود یا محدودیت اینترنت")
        if (date > 0) {
            val min = Math.abs(date - System.currentTimeMillis()) / 60000
            out += Check("ساعت گوشی", min < 5,
                if (min < 5) "درست است" else "$min دقیقه اختلاف دارد. TLS، Reality و اعتبار استخر ممکن است مختل شود؛ ساعت را روی «خودکار» بگذارید.")
        }
        if (!BackendClient.isConfigured(ctx)) out += Check("بک‌اند استخر", false, "آدرس یا کلید در assets/backend.json تنظیم نشده")
        else {
            val list = BackendClient.fetchPool(ctx, under)
            out += Check("بک‌اند استخر", list != null, if (list != null) "استخر امضاشده (تازه یا ذخیره‌شده): ${list.size} سرور" else "هیچ استخر معتبری پیدا نشد")
        }
        if (Engine.status.value == Status.Connected) {
            val ao = Engine.alwaysOn
            if (ao != null) out += Check("Always-on / Lockdown", ao && Engine.lockdown == true,
                if (ao && Engine.lockdown == true) "قطع‌کن‌اضطراری سیستم فعال است" else "برای جلوگیری از لو رفتن ترافیک با قطع شدن VPN: تنظیمات VPN ← Always-on و «بلاک ترافیک بدون VPN»")
        }
        out
    }

    /** Is the tunnel really carrying traffic, and does anything bypass it? */
    suspend fun leakTest(ctx: Context): List<Check> = withContext(Dispatchers.IO) {
        if (Engine.status.value != Status.Connected) return@withContext listOf(Check("تست نشت", false, "اول به VPN وصل شوید"))
        val out = mutableListOf<Check>()
        val under = PoolRepo.underlying(ctx)
        val viaVpn = trace("https://www.cloudflare.com/cdn-cgi/trace", null)
        val direct = if (under != null) trace("https://www.cloudflare.com/cdn-cgi/trace", under) else null
        val exitIp = viaVpn?.get("ip")
        val realIp = direct?.get("ip")
        out += when {
            viaVpn == null -> Check("IP خروجی", false, "از داخل تونل پاسخ معتبر دریافت نشد")
            realIp == null -> Check("IP خروجی", false, "IP مستقیم شبکه قابل سنجش نبود؛ مقایسه نشت قطعی نیست")
            realIp == exitIp -> Check("IP خروجی", false, "IP خروجی VPN با IP واقعی یکی است؛ تونل ترافیک را تغییر نداده است")
            else -> Check("IP خروجی", true, "IP خروجی ${exitIp ?: "?"} (کشور ${viaVpn["loc"] ?: "?"}) با IP مستقیم تفاوت دارد")
        }
        // IPv6: a v6 request must not reach the internet with the user's REAL v6 address.
        val real6 = if (under != null) trace("https://[2606:4700:4700::1111]/cdn-cgi/trace", under, 5000)?.get("ip") else null
        out += if (real6 == null) Check("IPv6", false, "آدرس IPv6 مستقیم قابل سنجش نبود؛ از این نتیجه نمی‌توان نبود نشت را نتیجه گرفت")
        else {
            val via6 = trace("https://[2606:4700:4700::1111]/cdn-cgi/trace", null, 5000)?.get("ip")
            if (via6 != null && via6 == real6) Check("IPv6", false, "آدرس IPv6 واقعی شما از تونل بیرون می‌رود (نشت)")
            else if (via6 != null) Check("IPv6", true, "IPv6 از مسیر VPN با آدرس متفاوت پاسخ داد")
            else Check("IPv6", false, "نتیجه IPv6 از داخل تونل قطعی نیست؛ تست را نمی‌توان موفق اعلام کرد")
        }
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val vpnNet = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
        val dns = vpnNet?.let { cm.getLinkProperties(it)?.dnsServers?.mapNotNull { a -> a.hostAddress } }.orEmpty()
        out += Check("DNS سیستم", dns.isNotEmpty() && dns.all { it.startsWith("172.19.") },
            if (dns.isEmpty()) "سرور DNS شبکه VPN پیدا نشد" else "سرور DNS: " + dns.joinToString() + if (dns.all { it.startsWith("172.19.") }) " (داخل تونل)" else " (خارج از تونل؛ احتمال نشت)")
        out
    }
}
