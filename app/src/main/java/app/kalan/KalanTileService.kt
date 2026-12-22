package app.kalan

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel

/** Quick Settings tile: one tap connects (last verified pool) or disconnects. */
class KalanTileService : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        val s = CoroutineScope(Dispatchers.Main + SupervisorJob())
        scope = s
        s.launch { Engine.status.collect { render(it) } }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
    }

    private fun render(st: Status) {
        val t = qsTile ?: return
        t.label = "SAEED VPN"
        t.state = if (st == Status.Connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.updateTile()
    }

    override fun onClick() {
        if (Engine.status.value != Status.Disconnected) {
            if (Engine.wireGuardSession) {
                Thread {
                    try { GoBackend(applicationContext).setState(KTunnel(), Tunnel.State.DOWN, null) }
                    catch (_: Exception) { Engine.wireGuardSession = false; Engine.status.value = Status.Disconnected }
                }.start()
            } else AutoConnect.stop(this)
            return
        }
        if (VpnService.prepare(this) != null) { openApp(); return }        // needs the one-time system consent dialog
        if (!AutoConnect.start(this)) openApp()                              // no verified pool cached yet
    }

    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }
}
