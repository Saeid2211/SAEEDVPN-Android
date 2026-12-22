#!/usr/bin/env sh
set -eu

# Usage:
#   sh upgrade_operator_adaptive_v3.sh /path/to/Star-src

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

targets = [
    root / "backend/config.actions.json",
    root / "app/src/main/assets/backend.json",
    root / "app/src/main/java/app/kalan/Models.kt",
    root / "app/src/main/java/app/kalan/VpnViewModel.kt",
    root / "app/src/main/java/app/kalan/PoolRepo.kt",
]
missing = [str(p) for p in targets if not p.is_file()]
if missing:
    raise SystemExit("پروژه معتبر نیست؛ فایل‌های زیر پیدا نشدند:\n" + "\n".join(missing))

def backup(path):
    dst = path.with_name(path.name + ".bak_operator_adaptive_v3_" + stamp)
    shutil.copy2(path, dst)

def write(path, text):
    # Direct write avoids sed -i rename/permission failures on Android shared storage.
    path.write_text(text, encoding="utf-8")

for path in targets:
    backup(path)

# Backend: 500 rolling candidates, 30 signed results, with enough quality reserve.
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

# Signed pool mirrors. No new untrusted server source is invented here.
backend_path = root / "app/src/main/assets/backend.json"
backend = json.loads(backend_path.read_text(encoding="utf-8"))
backend["backends"] = [
    "https://saeid2211.github.io/KalanBackend",
    "https://raw.githubusercontent.com/Saeid2211/KalanBackend/mirror",
    "https://cdn.jsdelivr.net/gh/Saeid2211/KalanBackend@mirror",
]
write(backend_path, json.dumps(backend, ensure_ascii=False, indent=2) + "\n")

# Central policy. Models.kt is the sole owner of these declarations.
models_path = root / "app/src/main/java/app/kalan/Models.kt"
models = models_path.read_text(encoding="utf-8")
import re
models = re.sub(r"const val MAX_POOL_SIZE = \d+", "const val MAX_POOL_SIZE = 30", models, count=1)
if "const val MAX_POOL_SIZE = 30" not in models:
    models += "\nconst val MAX_POOL_SIZE = 30\n"
if "const val ACTIVE_POOL_SIZE" not in models:
    models = models.replace("const val MAX_POOL_SIZE = 30", "const val MAX_POOL_SIZE = 30\nconst val ACTIVE_POOL_SIZE = 10\nconst val WARM_STANDBY_SIZE = 20", 1)
write(models_path, models)

# App: keep 30 candidates from the signed pool, rank them on the current phone
# network, show 10, and retain 20 warm replacements.
vm_path = root / "app/src/main/java/app/kalan/VpnViewModel.kt"
vm = vm_path.read_text(encoding="utf-8")
vm = vm.replace("limit = 12", "limit = MAX_POOL_SIZE")
vm = vm.replace(".take(12)", ".take(MAX_POOL_SIZE)")
vm = vm.replace("pool.value = all.take(6).map", "pool.value = all.take(ACTIVE_POOL_SIZE).map")
vm = vm.replace("backup.value = all.drop(6).take(6).map", "backup.value = all.drop(ACTIVE_POOL_SIZE).take(WARM_STANDBY_SIZE).map")
vm = vm.replace("pool.value = ranked.take(6)", "pool.value = ranked.take(ACTIVE_POOL_SIZE)")
vm = vm.replace("backup.value = ranked.drop(6).take(6)", "backup.value = ranked.drop(ACTIVE_POOL_SIZE).take(WARM_STANDBY_SIZE)")
vm = vm.replace("ranked.take(6) else ranked", "ranked.take(ACTIVE_POOL_SIZE) else ranked")
write(vm_path, vm)

# PoolRepo/worker: never truncate the signed pool back to the old 12-item limit.
repo_path = root / "app/src/main/java/app/kalan/PoolRepo.kt"
repo = repo_path.read_text(encoding="utf-8")
repo = repo.replace(".take(12)", ".take(MAX_POOL_SIZE)")
write(repo_path, repo)

# Keep the workflow's safety buffer shorter than pool expiry.
workflow = root / ".github/workflows/kalan-backend.yml"
if workflow.is_file():
    backup(workflow)
    text = workflow.read_text(encoding="utf-8").replace('cron: "*/30 * * * *"', 'cron: "*/20 * * * *"')
    write(workflow, text)

print("ارتقای اپراتورمحور با موفقیت اعمال شد.")
print("backend: 500 candidates / 30 signed pool entries")
print("app: 10 active / 20 warm standby")
print("تست شبکهٔ واقعی و رتبه‌بندی محلی قبلی حفظ شد.")
print("برای بررسی: grep -R -n 'MAX_POOL_SIZE\|ACTIVE_POOL_SIZE\|WARM_STANDBY_SIZE' app/src/main/java/app/kalan")
print("سپس: sh gradlew clean assembleDebug")
PY
