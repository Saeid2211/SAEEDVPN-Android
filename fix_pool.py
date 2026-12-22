import re

with open('app/src/main/java/app/kalan/PoolRepo.kt', 'r') as f:
    content = f.read()

old_section = '''        source = "untested"
        val repos = JSONArray(ctx.assets.open("repos.json").bufferedReader().readText())
        val urls = (0 until repos.length()).map { repos.getJSONObject(it).getString("url") }
        val links = coroutineScope { urls.map { u -> async { fetchResilient(ctx, u, net).take(80) } }.awaitAll() }.flatten().distinct()
        // Keep distinct credentials/configurations even when several share one host:port.
        // Hysteria2 is UDP-based and cannot be screened by TCP; keep it for sing-box urltest.
        val parsed = links.mapNotNull { LinkParser.parse("POOL", it) }.distinctBy { it.id }
            .filter { it.protocol != "WireGuard" }
        val sem = Semaphore(40)
        val tested = coroutineScope { parsed.map { s -> async { sem.withPermit { s to ping(s, 1500, net) } } }.awaitAll() }
            .filter { it.second > 0 || it.first.protocol == "Hysteria2" }
            .sortedBy { (if (it.second > 0) it.second else 9000) * quality(it.first) }
        val perHost = HashMap<String, Int>()
        tested.filter { p ->
            val n = perHost.getOrDefault(p.first.host, 0)
            perHost[p.first.host] = n + 1
            n < 2
        }.take(12)'''

new_section = '''        source = "untested"
        // Use AdvancedPoolFetcher: Fetch -> GeoIP Filter (US/DE/NL/GB) -> Ping -> Tunnel Test
        AdvancedPoolFetcher.fetchAndFilter(ctx, net)'''

if old_section in content:
    content = content.replace(old_section, new_section)
    print("OK PoolRepo updated")
else:
    print("ERROR section not found")

with open('app/src/main/java/app/kalan/PoolRepo.kt', 'w') as f:
    f.write(content)
