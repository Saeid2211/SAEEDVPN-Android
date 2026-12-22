package app.kalan

import android.content.Context

/** Per-app VPN routing. mode: "off" | "exclude" (listed apps bypass the VPN) | "include" (only listed apps use it). */
class Split(val mode: String, val packages: Set<String>)

object SplitTunnel {
    private fun p(ctx: Context) = ctx.getSharedPreferences("kalan", 0)
    fun load(ctx: Context): Split {
        val prefs = p(ctx)
        val mode = prefs.getString("split_mode", "off") ?: "off"
        val selected = (prefs.getStringSet("split_pkgs", emptySet()) ?: emptySet()).toSet()
        // In include-only mode the VPN app itself must also use the tunnel. Otherwise the
        // in-app tunnel verifier would escape through the underlying network and could
        // never prove that the selected applications actually have working connectivity.
        val effective = if (mode == "include") selected + ctx.packageName else selected - ctx.packageName
        return Split(mode, effective)
    }

    fun save(ctx: Context, mode: String, pkgs: Set<String>) {
        // Never persist the app's own package as a user choice. load() adds it only when
        // include-only mode is active, and keeps the UI's package selection semantics stable.
        p(ctx).edit().putString("split_mode", mode)
            .putStringSet("split_pkgs", pkgs - ctx.packageName).apply()
    }
}
