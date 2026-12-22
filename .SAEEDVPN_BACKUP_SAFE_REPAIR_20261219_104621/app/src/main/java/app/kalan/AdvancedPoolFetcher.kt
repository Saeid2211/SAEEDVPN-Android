package app.kalan

import android.content.Context
import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray

object AdvancedPoolFetcher {
    
    suspend fun fetchAndFilter(ctx: Context, net: Network?): List<Pair<Server, Int>> = withContext(Dispatchers.IO) {
        val repos = JSONArray(ctx.assets.open("repos.json").bufferedReader().readText())
        val urls = (0 until repos.length()).map { repos.getJSONObject(it).getString("url") }

        // مرحله ۱: دریافت لینک‌ها با پشتیبانی از CDN
        val links = coroutineScope {
            urls.map { url ->
                async {
                    try {
                        val list1 = Pools.fetch(url, net).take(50)
                        if (list1.isNotEmpty()) return@async list1
                        
                        val mirror = url.replace("raw.githubusercontent.com", "cdn.jsdelivr.net/gh")
                                        .replace("/refs/heads/", "@")
                                        .replace("/raw/", "@")
                        Pools.fetch(mirror, net).take(50)
                    } catch (e: Exception) { emptyList() }
                }
            }.awaitAll()
        }.flatten().distinct().take(300)

        if (links.isEmpty()) return@withContext emptyList()

        // مرحله ۲: پارس کردن
        val parsed = links.mapNotNull { LinkParser.parse("POOL", it) }
            .distinctBy { it.id }
            .filter { it.protocol != "WireGuard" }

        // مرحله ۳: تست پینگ سخت‌گیرانه (فقط زیر ۴۰۰ میلی‌ثانیه)
        val sem = Semaphore(40)
        val tested = coroutineScope {
            parsed.map { s ->
                async {
                    sem.withPermit {
                        val ping = PoolRepo.ping(s, 1000, net) // تایم‌اوت ۱ ثانیه
                        // فقط سرورهایی که پینگ واقعی بین ۱ تا ۳۵۰ دارند را نگه دار
                        if (ping > 0 && ping < 350) s to ping else null
                    }
                }
            }.awaitAll()
        }.filterNotNull()

        // مرحله ۴: مرتب‌سازی و انتخاب ۱۵ سرور برتر
        tested.sortedBy { it.second }.take(15)
    }
}
