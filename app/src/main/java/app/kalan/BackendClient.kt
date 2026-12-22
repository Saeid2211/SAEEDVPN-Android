package app.kalan

import android.content.Context
import android.net.Network
import android.system.Os
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.Signature
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec

class Announce(val messages: List<String>, val flags: Map<String, Boolean>, val latest: Int, val min: Int, val url: String, val notes: String)
class Metric(val ping: Int, val jitter: Int, val loss: Double, val speed: Double, val upload: Double, val uptime: Double)

/**
 * Talks to the SAEED VPN backend(s). Every pool is signed (ECDSA P-256); the app trusts it ONLY if the signature verifies with
 * a bundled key or a key learned from an earlier verified pool (key rotation). Several mirrors can be listed, the last
 * verified pool is cached, anti-rollback (seq) and expiry are enforced, and expiry uses network time, not the phone clock.
 */
object BackendClient {
    private class Cfg(val backends: List<String>, val keys: List<String>, val apiKey: String)

    @Volatile var announce: Announce? = null
    fun flag(name: String, default: Boolean): Boolean = announce?.flags?.get(name) ?: default

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("kalan", 0)

    private fun bundledKeys(ctx: Context): List<String> = try {
        val o = JSONObject(ctx.assets.open("backend.json").bufferedReader().readText())
        val keys = mutableListOf<String>()
        o.optString("publicKey").takeIf { it.isNotBlank() }?.let { keys.add(it) }
        o.optJSONArray("publicKeys")?.let { a -> for (i in 0 until a.length()) a.getString(i).takeIf { it.isNotBlank() }?.let { keys.add(it) } }
        keys.distinct()
    } catch (_: Exception) { emptyList() }

    private fun learnedKeys(ctx: Context): List<String> = try {
        val a = JSONArray(prefs(ctx).getString("bk_keys", "[]"))
        (0 until a.length()).map { a.getString(it) }
    } catch (_: Exception) { emptyList() }

    private fun cfg(ctx: Context): Cfg? = try {
        val o = JSONObject(ctx.assets.open("backend.json").bufferedReader().readText())
        val a = o.optJSONArray("backends") ?: JSONArray()
        val list = (0 until a.length()).map { a.getString(it).trim().trimEnd('/') }
            .filter { it.startsWith("https://") && !it.contains("REPLACE-") }   // https only; ignore the unedited placeholder
        val keys = (bundledKeys(ctx) + learnedKeys(ctx)).distinct()
        if (list.isEmpty() || keys.isEmpty()) null else Cfg(list, keys, o.optString("apiKey"))
    } catch (_: Exception) { null }

    /** True when backend.json has at least one real https backend and a public key. */
    fun isConfigured(ctx: Context): Boolean = cfg(ctx) != null

    fun verify(pubB64: String, body: ByteArray, sigB64: String): Boolean = try {
        val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.decode(pubB64, Base64.DEFAULT)))
        val sg = Signature.getInstance("SHA256withECDSA")
        sg.initVerify(pub)
        sg.update(body)
        sg.verify(Base64.decode(sigB64.trim(), Base64.DEFAULT))
    } catch (_: Exception) { false }

    private fun verifyAny(keys: List<String>, body: ByteArray, sig: String): String? = keys.firstOrNull { verify(it, body, sig) }

    private fun get(ctx: Context, url: String, apiKey: String, net: Network?, wantSigHeader: Boolean): Pair<ByteArray, String?>? {
        val u = URL(url)
        if (u.protocol != "https") return null
        val c = (net?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
        try {
            c.connectTimeout = 8000
            c.readTimeout = 15000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "SaeedVPN/1.0")
            c.setRequestProperty("Accept", "application/json, text/plain;q=0.9, */*;q=0.1")
            if (apiKey.isNotBlank()) c.setRequestProperty("X-Kalan-Key", apiKey)
            if (c.responseCode != HttpURLConnection.HTTP_OK) return null
            val declared = c.contentLengthLong
            if (declared > 2_000_000L) return null
            val date = c.date
            if (date > 0L) prefs(ctx).edit().putLong("clock_skew", date - System.currentTimeMillis()).apply()
            val body = c.inputStream.use { input ->
                val out = ByteArrayOutputStream(minOf(if (declared > 0) declared.toInt() else 8192, 64 * 1024))
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > 2_000_000) return null
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
            if (body.isEmpty()) return null
            return body to if (wantSigHeader) c.getHeaderField("X-Kalan-Signature") else null
        } finally {
            c.disconnect()
        }
    }

    private fun adoptKeys(ctx: Context, o: JSONObject) {
        val ks = o.optJSONArray("keys") ?: return            // absent = leave as is; present = authoritative list (revokes the rest)
        val bundled = bundledKeys(ctx)
        val out = JSONArray()
        for (i in 0 until minOf(ks.length(), 5)) {
            val k = ks.optString(i)
            if (k.isBlank() || k in bundled) continue
            try { KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.decode(k, Base64.DEFAULT))); out.put(k) } catch (_: Exception) {}
        }
        prefs(ctx).edit().putString("bk_keys", out.toString()).apply()
    }

    /** Parses an (already verified) pool document. */
    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun commitAccepted(ctx: Context, body: ByteArray) {
        val o = JSONObject(String(body, Charsets.UTF_8))
        val ok = prefs(ctx).edit()
            .putLong("bk_seq", o.optLong("seq"))
            .putString("bk_hash", sha256(body))
            .commit()
        if (!ok) throw IllegalStateException("cannot persist signed-pool anti-rollback state")
        adoptKeys(ctx, o)
    }

    private fun parse(ctx: Context, body: ByteArray, graceSeconds: Long): List<Pair<Server, Int>>? {
        val o = JSONObject(String(body, Charsets.UTF_8))
        val p = prefs(ctx)
        val seq = o.optLong("seq")
        val generated = o.optLong("generated")
        val validUntil = o.optLong("valid_until")
        val now = (System.currentTimeMillis() + p.getLong("clock_skew", 0)) / 1000
        // A signed response is still not trusted merely because its signature is valid: require a
        // monotonic sequence, reject alternate content at the same sequence, and enforce explicit expiry.
        val previousSeq = p.getLong("bk_seq", 0L)
        val previousHash = p.getString("bk_hash", "").orEmpty()
        if (seq < 1 || seq < previousSeq) return null
        if (seq == previousSeq && previousHash.isNotBlank() && previousHash != sha256(body)) return null
        if (generated <= 0 || validUntil <= generated || validUntil - generated > 48 * 3600L) return null
        if (generated > now + 10 * 60L || now > validUntil + graceSeconds) return null
        val arr = o.getJSONArray("servers")
        val out = mutableListOf<Pair<Server, Int>>()
        val scores = HashMap<String, Int>()
        val countries = HashMap<String, String>()
        val metrics = HashMap<String, Metric>()
        for (i in 0 until arr.length()) {
            val e = arr.getJSONObject(i)
            val checked = e.optLong("checked")
            val ping = e.optInt("ping", 0)
            // A valid signature alone does not make an old individual test result current.
            if (checked <= 0L || checked > generated + 60L || generated - checked > 3 * 3600L || ping <= 0) continue
            val s = LinkParser.parse("POOL", e.optString("link")) ?: continue
            out.add(s to ping)
            scores[s.id] = Math.round(e.optDouble("score", 0.0)).toInt()
            e.optString("country").takeIf { it.length == 2 }?.let { countries[s.id] = it.uppercase() }
            metrics[s.id] = Metric(e.optInt("ping", 0), e.optInt("jitter", 0), e.optDouble("loss", 0.0),
                e.optDouble("speed", 0.0), e.optDouble("upload", 0.0), e.optDouble("uptime", 1.0))
        }
        // Accept a partially healthy, signed pool. A fresh set of 1-5 verified servers is
        // safer and more useful than rejecting it and silently retaining older candidates.
        if (out.isEmpty()) return null
        PoolRepo.scores = scores
        PoolRepo.countries = countries
        PoolRepo.metrics = metrics
        val msgs = o.optJSONArray("messages")
        val flags = HashMap<String, Boolean>()
        o.optJSONObject("flags")?.let { f -> f.keys().forEach { k -> flags[k] = f.optBoolean(k) } }
        val app = o.optJSONObject("app")
        announce = Announce(
            messages = if (msgs == null) emptyList() else (0 until msgs.length()).map { msgs.optString(it) }.filter { it.isNotBlank() },
            flags = flags, latest = app?.optInt("latest", 0) ?: 0, min = app?.optInt("min", 0) ?: 0,
            url = app?.optString("url").orEmpty(), notes = app?.optString("notes").orEmpty())
        return out.sortedByDescending { scores[it.first.id] ?: 0 }
    }

    /** One signed envelope is committed with a same-directory POSIX rename; body and signature cannot split. */
    private fun writeAtomically(file: File, bytes: ByteArray) {
        val temp = File(file.parentFile, file.name + ".${System.nanoTime()}.tmp")
        try {
            FileOutputStream(temp).use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
            Os.rename(temp.absolutePath, file.absolutePath)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun save(ctx: Context, body: ByteArray, sig: String): Boolean = try {
        val envelope = JSONObject()
            .put("v", 1)
            .put("body", Base64.encodeToString(body, Base64.NO_WRAP))
            .put("sig", sig.trim())
            .toString().toByteArray(Charsets.UTF_8)
        writeAtomically(File(ctx.filesDir, "bk_pool.cache"), envelope)
        true
    } catch (_: Exception) { false }

    private fun loadCached(ctx: Context, c: Cfg): List<Pair<Server, Int>>? {
        return try {
        val envelope = File(ctx.filesDir, "bk_pool.cache")
        val body: ByteArray
        val sig: String
        if (envelope.isFile) {
            if (envelope.length() > 2_800_000L) return null
            val cached = JSONObject(envelope.readText())
            if (cached.optInt("v") != 1) return null
            body = Base64.decode(cached.getString("body"), Base64.DEFAULT)
            sig = cached.getString("sig")
        } else {
            // Read the previous two-file cache for one-time migration; the next successful fetch writes an envelope.
            body = File(ctx.filesDir, "bk_pool.json").readBytes()
            sig = File(ctx.filesDir, "bk_pool.sig").readText()
        }
        if (body.size > 2_000_000) return null
        if (verifyAny(c.keys, body, sig) == null) return null
        val parsed = parse(ctx, body, 0L) ?: return null
        // Complete a commit that may have been interrupted after the atomic cache rename.
        // This keeps the anti-rollback floor in sync with the exact signed cache we just accepted.
        commitAccepted(ctx, body)
        parsed
        } catch (_: Exception) { null }
    }

    /** Strict cache accessor used by background/Quick Settings auto-connect. No stale grace period. */
    fun loadVerifiedCachedPool(ctx: Context): List<Pair<Server, Int>>? {
        val c = cfg(ctx) ?: return null
        val result = loadCached(ctx, c) ?: return null
        if (result.isNotEmpty()) {
            PoolRepo.verified = true
            PoolRepo.source = "verified"
        }
        return result.takeIf { it.isNotEmpty() }
    }

    /** Verified server list (real measured delay in ms), or null if no backend is configured / nothing verified is available. */
    fun fetchPool(ctx: Context, net: Network?): List<Pair<Server, Int>>? {
        val c = cfg(ctx) ?: return null
        for (b in c.backends.shuffled()) {
            // 1) API endpoint with signature header, 2) static mirror: pool.json + pool.sig
            for (mode in 0..1) {
                try {
                    val (body, sig) = if (mode == 0) {
                        get(ctx, "$b/v1/pool", c.apiKey, net, true) ?: continue
                    } else {
                        val p = get(ctx, "$b/pool.json", c.apiKey, net, false) ?: continue
                        val s = get(ctx, "$b/pool.sig", c.apiKey, net, false) ?: continue
                        p.first to String(s.first, Charsets.UTF_8)
                    }
                    if (sig == null || verifyAny(c.keys, body, sig) == null) {
                        // Static hosts serve pool.json and pool.sig separately; during a deploy they can briefly disagree.
                        if (mode == 1) Thread.sleep(2500)
                        continue
                    }
                    val list = parse(ctx, body, 0L) ?: continue
                    if (!save(ctx, body, sig)) continue
                    commitAccepted(ctx, body)
                    return list
                } catch (_: Exception) {}
            }
        }
        return loadCached(ctx, c)
    }

    /** Exports only the currently valid signed pool, including after migration to the atomic cache envelope. */
    fun exportPool(ctx: Context): File? {
        return try {
        val c = cfg(ctx) ?: return null
        val envelope = File(ctx.filesDir, "bk_pool.cache")
        val body: ByteArray
        val sig: String
        if (envelope.isFile) {
            if (envelope.length() > 2_800_000L) return null
            val cached = JSONObject(envelope.readText())
            if (cached.optInt("v") != 1) return null
            body = Base64.decode(cached.getString("body"), Base64.DEFAULT)
            sig = cached.getString("sig")
        } else {
            // One-time compatibility with the pre-envelope cache used by already-installed builds.
            body = File(ctx.filesDir, "bk_pool.json").readBytes()
            sig = File(ctx.filesDir, "bk_pool.sig").readText().trim()
        }
        if (body.size > 2_000_000 || verifyAny(c.keys, body, sig) == null || parse(ctx, body, 0L) == null) return null
        val directory = File(ctx.cacheDir, "shared").apply { mkdirs() }
        val f = File(directory, "saeedvpn-pool.svp")
        val output = JSONObject().put("v", 1)
            .put("body", Base64.encodeToString(body, Base64.NO_WRAP)).put("sig", sig).toString()
            .toByteArray(Charsets.UTF_8)
        writeAtomically(f, output)
        f
        } catch (_: Exception) { null }
    }

    /** Accepts a pool file from someone else ONLY if it verifies, is not expired and is not older than what we already have. */
    fun importPool(ctx: Context, text: String): String? {
        val c = cfg(ctx) ?: return "بک‌اند تنظیم نشده است (assets/backend.json)"
        return try {
            val o = JSONObject(text)
            val body = Base64.decode(o.getString("body"), Base64.DEFAULT)
            val sig = o.getString("sig")
            if (body.size > 2_000_000) return "فایل بزرگ‌تر از حد مجاز است"
            if (verifyAny(c.keys, body, sig) == null) return "امضای فایل معتبر نیست"
            if (parse(ctx, body, 0L) == null) return "این استخر منقضی یا قدیمی‌تر از استخر فعلی است"
            if (!save(ctx, body, sig)) return "ذخیره امن استخر ناموفق بود"
            commitAccepted(ctx, body)
            null
        } catch (_: Exception) { "فایل نامعتبر است" }
    }
}
