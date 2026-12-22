package app.kalan

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Network
import android.os.Build
import android.util.Base64
import androidx.core.app.NotificationCompat
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

object Pools {
    private val SCHEMES = listOf("vless://", "vmess://", "trojan://", "ss://")

    /** Downloads a subscription (plain or base64) and returns the share links inside it. */
    fun fetch(url: String, net: Network? = null): List<String> {
        var connection: HttpURLConnection? = null
        return try {
            val u = URL(url)
            // Raw subscriptions are an opt-in fallback only; never fetch them over cleartext HTTP.
            if (u.protocol != "https") return emptyList()
            connection = (net?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
            connection.connectTimeout = 8_000
            connection.readTimeout = 15_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", "SaeedVPN/1.0")
            connection.setRequestProperty("Accept", "text/plain, application/octet-stream;q=0.9, */*;q=0.1")
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return emptyList()
            val declared = connection.contentLengthLong
            if (declared > 4_000_000L) return emptyList()
            val body = ByteArrayOutputStream(minOf(if (declared > 0) declared.toInt() else 16_384, 64 * 1024))
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > 4_000_000) return emptyList()
                    body.write(buffer, 0, count)
                }
            }
            var text = body.toString("UTF-8")
            if (!text.contains("://")) text = LinkParser.b64(text)
            text.lineSequence().map { it.trim() }
                .filter { line -> line.length <= 16_384 && SCHEMES.any { line.startsWith(it) } }
                .distinct().take(2_000).toList()
        } catch (_: Exception) {
            emptyList()
        } finally {
            connection?.disconnect()
        }
    }
}

object Notifier {
    fun show(ctx: Context, items: List<Pair<Server, Int>>) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (items.isEmpty()) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("pool", "SAEED VPN servers", NotificationManager.IMPORTANCE_LOW))
        val text = items.joinToString("\n") { "${it.first.protocol} · ${it.first.host.take(22)} · ${it.second} ms" }
        val n = NotificationCompat.Builder(ctx, "pool")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("SAEED VPN · سریع‌ترین سرورها")
            .setContentText("${items.size} سرور پاسخگو، بهترین: ${items.first().second} ms")
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true).build()
        nm.notify(1, n)
    }
}
