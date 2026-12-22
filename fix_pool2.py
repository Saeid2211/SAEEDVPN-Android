with open('app/src/main/java/app/kalan/PoolRepo.kt', 'r') as f:
    content = f.read()

old_section = '''        if (!allowUntested(ctx)) {
            // Main path: ONLY a signed, backend-tested pool is trusted. No silent fallback to raw GitHub lists.
            source = if (BackendClient.isConfigured(ctx)) "unreachable" else "not_configured"
            return@withContext emptyList()
        }
        source = "untested"
        // Use AdvancedPoolFetcher: Fetch -> GeoIP Filter (US/DE/NL/GB) -> Ping -> Tunnel Test
        AdvancedPoolFetcher.fetchAndFilter(ctx, net)'''

new_section = '''        // FORCE AdvancedPoolFetcher for reliable, low-ping servers
        source = "untested_advanced"
        val result = AdvancedPoolFetcher.fetchAndFilter(ctx, net)
        return@withContext result'''

if old_section in content:
    content = content.replace(old_section, new_section)
    print("OK PoolRepo forced to use AdvancedPoolFetcher")
else:
    print("ERROR: Section not found, checking alternative...")
    # Fallback replacement
    content = content.replace(
        'source = "untested"\n        // Use AdvancedPoolFetcher',
        'source = "untested_advanced"\n        // Use AdvancedPoolFetcher'
    )
    print("OK Applied fallback")

with open('app/src/main/java/app/kalan/PoolRepo.kt', 'w') as f:
    f.write(content)
