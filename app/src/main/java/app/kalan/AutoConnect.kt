package app.kalan

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/** Connects with the last verified pool without the main screen (used by the Quick Settings tile). */
object AutoConnect {
    fun start(ctx: Context): Boolean {
        // Quick Settings never connects from a raw or locally edited cache: only the signed,
        // unexpired backend document is eligible for unattended connection.
        val servers = BackendClient.loadVerifiedCachedPool(ctx)?.take(MAX_POOL_SIZE)?.map { it.first } ?: return false
        if (servers.isEmpty()) return false
        val built = try { SingBoxConfig.build(servers, null, SplitTunnel.load(ctx)) } catch (_: Exception) { return false }
        Engine.group = built.used
        Engine.delays.value = emptyMap()
        Engine.active.value = null
        val i = Intent(ctx, KalanVpnService::class.java).setAction(KalanVpnService.ACTION_START).putExtra(KalanVpnService.EXTRA_CONFIG, built.json)
        ContextCompat.startForegroundService(ctx, i)
        return true
    }

    fun stop(ctx: Context) {
        ctx.startService(Intent(ctx, KalanVpnService::class.java).setAction(KalanVpnService.ACTION_STOP))
    }
}
