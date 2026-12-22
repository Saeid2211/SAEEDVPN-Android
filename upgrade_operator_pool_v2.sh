#!/usr/bin/env sh
set -eu

PROJECT_DIR=${1:-.}
PROJECT_DIR=$(cd "$PROJECT_DIR" && pwd)
export PROJECT_DIR

python3 - <<'PY'
import json
import os
import shutil
import time
from pathlib import Path

root = Path(os.environ["PROJECT_DIR"])
stamp = time.strftime("%Y%m%d_%H%M%S")

files = [
    root / "backend/config.actions.json",
    root / "app/src/main/assets/backend.json",
    root / "app/src/main/java/app/kalan/Models.kt",
    root / "app/src/main/java/app/kalan/VpnViewModel.kt",
]
missing = [str(p) for p in files if not p.is_file()]
if missing:
    raise SystemExit("پروژه معتبر نیست؛ این فایل‌ها پیدا نشدند:\n" + "\n".join(missing))

def backup(p):
    dst = p.with_name(p.name + ".bak_operator_pool_v2_" + stamp)
    shutil.copy2(p, dst)
    return dst

def write(p, text):
    p.write_text(text, encoding="utf-8")

backups = [backup(p) for p in files]

# Backend rolling inventory and signed publication size.
cfg_path = root / "backend/config.actions.json"
cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
cfg.update({
    "batch_size": 50,
    "parallel": 20,
    "max_candidates": 500,
    "pool_size": 30,
    "pool_valid_hours": 6,
    "max_pool_age_hours": 2,
    "min_publish_checks": 20,
    "min_pool_servers": 20,
})
write(cfg_path, json.dumps(cfg, ensure_ascii=False, indent=2) + "\n")

# Three signed-pool delivery paths. The signature remains the same on every mirror.
backend_path = root / "app/src/main/assets/backend.json"
backend = json.loads(backend_path.read_text(encoding="utf-8"))
backend["backends"] = [
    "https://saeid2211.github.io/KalanBackend",
    "https://raw.githubusercontent.com/Saeid2211/KalanBackend/mirror",
    "https://cdn.jsdelivr.net/gh/Saeid2211/KalanBackend@mirror",
]
write(backend_path, json.dumps(backend, ensure_ascii=False, indent=2) + "\n")

# Central pool sizes. MAX_POOL_SIZE is the signed hot+warm set, not the visible UI count.
models = root / "app/src/main/java/app/kalan/Models.kt"
text = models.read_text(encoding="utf-8")
if "const val MAX_POOL_SIZE = 10" in text:
    text = text.replace("const val MAX_POOL_SIZE = 10", "const val MAX_POOL_SIZE = 30\nconst val ACTIVE_POOL_SIZE = 10\nconst val WARM_STANDBY_SIZE = 20")
elif "const val MAX_POOL_SIZE = 30" not in text:
    raise SystemExit("تعریف MAX_POOL_SIZE در Models.kt با نسخهٔ شناخته‌شده مطابقت ندارد")
write(models, text)

# App UI/selection split: 10 active + 20 warm standby. Keep notification count at 6.
vm_path = root / "app/src/main/java/app/kalan/VpnViewModel.kt"
vm = vm_path.read_text(encoding="utf-8")
replacements = {
    "pool.value = all.take(6).map": "pool.value = all.take(ACTIVE_POOL_SIZE).map",
    "backup.value = all.drop(6).take(6).map": "backup.value = all.drop(ACTIVE_POOL_SIZE).take(WARM_STANDBY_SIZE).map",
    "limit = 12": "limit = MAX_POOL_SIZE",
    "pool.value = ranked.take(6)": "pool.value = ranked.take(ACTIVE_POOL_SIZE)",
    "backup.value = ranked.drop(6).take(6)": "backup.value = ranked.drop(ACTIVE_POOL_SIZE).take(WARM_STANDBY_SIZE)",
    "ranked.take(6) else ranked": "ranked.take(ACTIVE_POOL_SIZE) else ranked",
}
for old, new in replacements.items():
    text = text.replace(old, new)
write(vm_path, text)

# Reduce scheduled backend interval as an additional freshness buffer.
workflow = root / ".github/workflows/kalan-backend.yml"
if workflow.is_file():
    backup(workflow)
    text = workflow.read_text(encoding="utf-8").replace('cron: "*/30 * * * *"', 'cron: "*/20 * * * *"')
    write(workflow, text)

print("ارتقای pool با موفقیت اعمال شد.")
print("۵۰۰ کاندیدا | ۳۰ سرور امضاشده | ۱۰ فعال | ۲۰ ذخیره")
print("نسخه‌های پشتیبان با پسوند .bak_operator_pool_v2_ ساخته شدند.")
PY

echo
echo "بررسی مقادیر:"
grep -nE "MAX_POOL_SIZE|ACTIVE_POOL_SIZE|WARM_STANDBY_SIZE" \
  "$PROJECT_DIR/app/src/main/java/app/kalan/Models.kt"
echo
echo "اکنون بیلد بگیر:"
echo "cd \"$PROJECT_DIR\" && sh gradlew clean assembleDebug"
