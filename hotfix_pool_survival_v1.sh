#!/usr/bin/env sh
set -eu

PROJECT_DIR=\${1:-.}
PROJECT_DIR=\$(cd "\$PROJECT_DIR" && pwd)
export PROJECT_DIR

python3 - <<'PY'
import os
import shutil
import time
from pathlib import Path

root = Path(os.environ["PROJECT_DIR"])
stamp = time.strftime("%Y%m%d_%H%M%S")
paths = [
    root / "app/src/main/java/app/kalan/TunnelVerifier.kt",
    root / "app/src/main/java/app/kalan/LinkParser.kt",
    root / "app/src/main/java/app/kalan/VpnViewModel.kt",
]
missing = [str(p) for p in paths if not p.is_file()]
if missing:
    raise SystemExit("این فایل‌ها پیدا نشدند:\n" + "\n".join(missing))

def backup(p):
    q = p.with_name(p.name + ".bak_pool_survival_v1_" + stamp)
    shutil.copy2(p, q)

def save(p, text):
    p.write_text(text, encoding="utf-8")

for p in paths:
    backup(p)

# Make the tunnel verifier accept a completed HTTPS response from a reachable
# endpoint, including a provider-side 403/404. Socket/DNS failures still fail.
tv = paths[0]
text = tv.read_text(encoding="utf-8")
text = text.replace("https://cp.cloudflare.com/generate_204", "https://www.cloudflare.com/cdn-cgi/trace")
start = text.find("                val code = connection.responseCode")
end = text.find("            } catch (e: Exception) {", start)
if start < 0 or end < 0:
    raise SystemExit("بخش بررسی پاسخ HTTPS در TunnelVerifier.kt پیدا نشد")
replacement = (
    "                val code = connection.responseCode\n"
    "                if (code in 200..499) {\n"
    "                    lastDetail = \"$host: HTTPS OK ($code)\"\n"
    "                    val elapsed = ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(1L).toInt()\n"
    "                    return Result(true, lastDetail, elapsed)\n"
    "                }\n"
    "                failures += \"$host: HTTP $code\"\n"
)
text = text[:start] + replacement + text[end:]
save(tv, text)

# Use the same endpoint for sing-box URL tests.
lp = paths[1]
text = lp.read_text(encoding="utf-8")
text = text.replace("https://cp.cloudflare.com/generate_204", "https://www.cloudflare.com/cdn-cgi/trace")
save(lp, text)

# Preserve the last verified pool when all current probes fail transiently.
vm = paths[2]
text = vm.read_text(encoding="utf-8")
marker = "            // All candidates have now completed a real in-tunnel test and failed: remove them visibly."
start = text.find(marker)
end_marker = "            PoolRepo.saveCache(getApplication(), emptyList())"
end = text.find(end_marker, start)
if start < 0 or end < 0:
    raise SystemExit("بلوک پاک‌کردن pool در onDelays پیدا نشد")
end = text.find("\n", end) + 1
replacement = (
    "            // A transient probe failure must never destroy the last verified pool.\n"
    "            // Keep the current active/warm set; the next refresh will retry it.\n"
    "            error.value = \"آزمون فعلی HTTPS ناموفق بود؛ فهرست تأییدشدهٔ قبلی حفظ شد و دوباره تلاش می‌شود.\"\n"
)
text = text[:start] + replacement + text[end:]

# Do not clear the visible pool when a refresh has no new signed result.
old_clear = (
    "                        cand = emptyList()\n"
    "                        pool.value = emptyList()\n"
    "                        backup.value = emptyList()\n"
)
text = text.replace(old_clear, "                        // Keep the previous verified active/warm pool on transient refresh failure.\n", 1)
save(vm, text)

print("hotfix با موفقیت اعمال شد.")
print("Cloudflare 403 دیگر شکست قطعی تونل محسوب نمی‌شود.")
print("pool تأییدشده در خطای موقت پاک نمی‌شود.")
print("نسخه‌های پشتیبان با پسوند .bak_pool_survival_v1_ ساخته شدند.")
PY

echo "اکنون اجرا کن:"
echo "sh gradlew clean assembleDebug"
