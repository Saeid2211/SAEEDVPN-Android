package app.kalan

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class Session(val start: Long, val durationMs: Long, val up: Long, val down: Long)

/** Local-only usage history (never leaves the phone). */
object Stats {
    fun record(ctx: Context, s: Session) {
        if (s.durationMs < 3000) return
        val p = ctx.getSharedPreferences("kalan", 0)
        val a = try { JSONArray(p.getString("stats", "[]")) } catch (_: Exception) { JSONArray() }
        a.put(JSONObject().put("t", s.start).put("d", s.durationMs).put("u", s.up).put("w", s.down))
        val keep = JSONArray()
        for (i in maxOf(0, a.length() - 100) until a.length()) keep.put(a.get(i))
        p.edit().putString("stats", keep.toString()).apply()
    }

    fun load(ctx: Context): List<Session> = try {
        val a = JSONArray(ctx.getSharedPreferences("kalan", 0).getString("stats", "[]"))
        (0 until a.length()).map { val o = a.getJSONObject(it); Session(o.optLong("t"), o.optLong("d"), o.optLong("u"), o.optLong("w")) }.reversed()
    } catch (_: Exception) { emptyList() }

    fun fmtBytes(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024L * 1024 -> "%.1f KB".format(b / 1024.0)
        b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / 1048576.0)
        else -> "%.2f GB".format(b / 1073741824.0)
    }
}
