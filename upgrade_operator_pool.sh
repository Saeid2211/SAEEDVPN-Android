#!/usr/bin/env sh
set -eu

# Usage:
#   sh upgrade_operator_pool.sh /path/to/Star-src
# If omitted, the current directory is used.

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
required = [
    root / "backend/config.actions.json",
    root / "app/src/main/java/app/kalan/PoolRepo.kt",
    root / "app/src/main/java/app/kalan/VpnViewModel.kt",
    root / "app/src/main/assets/backend.json",
]
missing = [str(p) for p in required if not p.is_file()]
if missing:
    raise SystemExit("این پوشه پروژه معتبر نیست؛ فایل‌های زیر پیدا نشدند:\n" + "\n".join(missing))

stamp = time.strftime("%Y%m%d_%H%M%S")
backed = []

def backup(path: Path):
    dst = path.with_name(path.name + ".bak_operator_pool_" + stamp)
    shutil.copy2(path, dst)
    backed.append(dst)

def write(path: Path, text: str):
    path.write_text(text, encoding="utf-8")

def replace_required(text: str, old: str, new: str, path: Path):
    count = text.count(old)
    if count == 0:
        raise SystemExit(f"الگوی مورد انتظار در {path} پیدا نشد:\n{old}")
    return text.replace(old, new), count

# 1) Backend: retain a large rolling candidate inventory and publish a hot/warm pool.
cfg_path = root / "backend/config.actions.json"
backup(cfg_path)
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

# 2) App: configure three independent delivery paths for the same signed pool.
backend_path = root / "app/src/main/assets/backend.json"
backup(backend_path)
backend = json.loads(backend_path.read_text(encoding="utf-8"))
primary = "https://saeid2211.github.io/KalanBackend"
mirrors = [
    primary,
    "https://raw.githubusercontent.com/Saeid2211/KalanBackend/mirror",
    "https://cdn.jsdelivr.net/gh/Saeid2211/KalanBackend@mirror",
]
backend["backends"] = mirrors
write(backend_path, json.dumps(backend, ensure_ascii=False, indent=2) + "\n")

# 3) Centralize the app's visible/hot/warm policy.
policy_path = root / "app/src/main/java/app/kalan/PoolPolicy.kt"
if policy_path.exists():
    backup(policy_path)
write(policy_path, """package app.kalan

/** Single source of truth for the signed pool layout. */
object PoolPolicy {
    const val VISIBLE = 10
    const val WARM_STANDBY = 20
    const val PUBLISHED = VISIBLE + WARM_STANDBY
}
""")

# 4) Make every pool boundary use the centralized policy.
pool_path = root / "app/src/main/java/app/kalan/PoolRepo.kt"
backup(pool_path)
pool = pool_path.read_text(encoding="utf-8")
pool, _ = replace_required(pool, "bk.take(12)", "bk.take(PoolPolicy.PUBLISHED)", pool_path)
pool, _ = replace_required(pool, "signed.take(12)", "signed.take(PoolPolicy.PUBLISHED)", pool_path)
pool, _ = replace_required(pool, "PoolRepo.refresh(applicationContext).take(12)", "PoolRepo.refresh(applicationContext).take(PoolPolicy.PUBLISHED)", pool_path)
write(pool_path, pool)

vm_path = root / "app/src/main/java/app/kalan/VpnViewModel.kt"
backup(vm_path)
vm = vm_path.read_text(encoding="utf-8")
for old in (
    "all.take(12)",
    "best.take(12)",
    "selected = live.take(12)",
    "distinctBy { it.id }.take(12)",
):
    vm = vm.replace(old, old.replace("12", "PoolPolicy.PUBLISHED"))
vm, _ = replace_required(vm, "pool.value = all.take(6).map", "pool.value = all.take(PoolPolicy.VISIBLE).map", vm_path)
vm, _ = replace_required(vm, "backup.value = all.drop(6).take(6).map", "backup.value = all.drop(PoolPolicy.VISIBLE).take(PoolPolicy.WARM_STANDBY).map", vm_path)
vm, _ = replace_required(vm, "pool.value = ranked.take(6)", "pool.value = ranked.take(PoolPolicy.VISIBLE)", vm_path)
vm, _ = replace_required(vm, "backup.value = ranked.drop(6).take(6)", "backup.value = ranked.drop(PoolPolicy.VISIBLE).take(PoolPolicy.WARM_STANDBY)", vm_path)
vm = vm.replace("limit = 12", "limit = PoolPolicy.PUBLISHED")
write(vm_path, vm)

# 5) Run the backend more frequently. This is still only a safety net; a reliable
# external scheduler/server should also dispatch the workflow when GitHub delays cron.
workflow = root / ".github/workflows/kalan-backend.yml"
if workflow.is_file():
    backup(workflow)
    text = workflow.read_text(encoding="utf-8")
    if 'cron: "*/30 * * * *"' in text:
        text = text.replace('cron: "*/30 * * * *"', 'cron: "*/20 * * * *"')
    write(workflow, text)

print("ارتقا با موفقیت اعمال شد.")
print("پروژه:", root)
print("تنظیم جدید: ۵۰۰ کاندیدا، ۳۰ سرور منتشرشده، ۱۰ سرور نمایشی و ۲۰ سرور ذخیره")
print("نسخه‌های پشتیبان:")
for p in backed:
    print(" -", p)
PY

echo
echo "اکنون بیلد را اجرا کن:"
echo "  cd \"$PROJECT_DIR\" && sh gradlew clean assembleDebug"
