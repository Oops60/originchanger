#!/bin/bash
# BatteryHollow / 新框架 (Zygisk Next 1.5.2 + LSPosed 2.2.1) 注入链修复
#
# 症状：框架服务正常(lspctl connected / 8 installed / 模块 enabled=1 / scope 勾选)，
#       但所有 app 进程都没加载 framework.dex，modules_*.log 只有空头，guard 不重建。
# 根因方向：ZygiskNext 的 zygisk 模块没下发到 zygote-fork 的进程
#       (zn dump 显示 Injected Processes 只有 artd；exp_hook / anonymous memory)。
#
# 用法：bash tools/fix-zygisk.sh [check|fix]
#   check  只体检，不改任何东西
#   fix    默认：恢复默认注入方式 + 重载模块 + 装管理器 + 装新 APK + 修库 + 软重启 + 验证
# ⚠ 会软重启 framework（不关机、不丢临时 root），手机会短暂黑屏约 15-30s。
set -uo pipefail
export MSYS_NO_PATHCONV=1

ADB=${ADB:-D:/Android_SDK/platform-tools/adb.exe}
ROOT=$(cd "$(dirname "$0")/.." && pwd)
ROOT_WIN=$(cd "$(dirname "$0")/.." && pwd -W)
MODE=${1:-fix}
APK="$ROOT_WIN/out/BatteryHollow.apk"
REMOTE=/data/local/tmp/bh-fix-zygisk.sh
LOCAL="$ROOT/out/.deploy/bh-fix-zygisk-dev.sh"
LOCAL_WIN="$ROOT_WIN/out/.deploy/bh-fix-zygisk-dev.sh"

mkdir -p "$(dirname "$LOCAL")"

cat > "$LOCAL" <<'EOS'
#!/system/bin/sh
MODE=${1:-fix}
ZD=/data/adb/modules/zygisksu/bin/zygiskd
LDIR=/data/adb/modules/zygisk_lsposed
PKG=com.vivo.batteryhollow
DB=/data/adb/lspd/config/modules_config.db
GUARDS="/data/user_de/0/com.android.systemui/batteryhollow.guard /data/data/com.android.systemui/batteryhollow.guard /data/user/0/com.android.systemui/batteryhollow.guard"

echo "=== 0) root / 现状 ==="
id
echo "-- zn dump (注入了哪些进程) --"
$ZD dump-zn 2>&1 | head -n 25
echo "-- lspctl --"
$LDIR/lspctl status 2>&1 | head -n 10

if [ "$MODE" = "check" ]; then echo "=== CHECK DONE ==="; exit 0; fi

echo "=== 1) 恢复 ZygiskNext 默认注入方式 ==="
echo "-- exp_hook disable --";      $ZD exp_hook disable 2>&1
echo "-- memory-type default --";  $ZD memory-type default 2>&1
echo "-- linker system --";        $ZD linker system 2>&1
echo "-- reload zygisk_lsposed --"; $ZD znmod reload zygisk_lsposed 2>&1
echo "-- status after --"
$ZD status 2>&1 | grep -iE 'deny|hook|inject|zygote|module|memory|linker'

echo "=== 2) 安装 LSPosed 管理器(若缺失) ==="
pm list packages 2>/dev/null | grep -qi 'org.lsposed.manager' \
  && echo "manager=installed" \
  || { pm install -r "$LDIR/manager.apk" 2>&1; echo "manager=install-attempted"; }

echo "=== 3) 修库 + 清 guard ==="
if command -v sqlite3 >/dev/null 2>&1; then
  NEWPATH=$(pm path "$PKG" 2>/dev/null | sed -n 's/^package://p' | head -1)
  echo "NEWPATH=$NEWPATH"
  [ -n "$NEWPATH" ] && {
    sqlite3 "$DB" "INSERT OR IGNORE INTO modules(module_pkg_name,apk_path) VALUES('$PKG','$NEWPATH'); UPDATE modules SET apk_path='$NEWPATH' WHERE module_pkg_name='$PKG';" 2>&1
    sqlite3 "$DB" "INSERT OR REPLACE INTO modules_state(module_pkg_name,user_id,enabled,scope_request_blocked) VALUES('$PKG',0,1,0);" 2>&1
    sqlite3 "$DB" "INSERT OR IGNORE INTO scope(module_pkg_name,app_pkg_name,user_id) VALUES('$PKG','com.android.systemui',0);" 2>&1
  }
else
  echo "NO_SQLITE3 — 跳过在线修库"
fi
for g in $GUARDS; do rm -f "$g"; done

echo "=== 4) 软重启 framework ==="
ksud soft-reboot 2>&1 &
echo "SOFT_REBOOT_SENT"
EOS

"$ADB" devices >/dev/null 2>&1 || { echo "adb 不可用: $ADB"; exit 1; }
state=$("$ADB" get-state 2>/dev/null | tr -d '\r')
[ "$state" = "device" ] || { echo "设备未在线（重插 USB 后再跑）"; exit 1; }

echo "=== 装新 APK ==="
"$ADB" install -r "$APK" 2>&1 | tr -d '\r'

"$ADB" push "$LOCAL_WIN" "$REMOTE" >/dev/null || { echo "push 失败 ($LOCAL_WIN)"; exit 1; }
echo "===== fix-zygisk mode=$MODE ====="
"$ADB" shell "su -c 'sh $REMOTE $MODE'" 2>&1 | tr -d '\r'

if [ "$MODE" != "check" ]; then
  echo "===== 等待 framework 恢复 ====="
  OLD=$("$ADB" shell "pidof com.android.systemui" 2>/dev/null | tr -d '\r')
  echo "old SystemUI=$OLD"
  NEW=""
  for i in $(seq 1 40); do
    sleep 2
    P=$("$ADB" shell "pidof com.android.systemui" 2>/dev/null | tr -d '\r')
    case "$P" in ''|*[!0-9]*) continue;; esac
    if [ "$P" != "$OLD" ]; then NEW=$P; echo "new SystemUI=$NEW after $((i*2))s"; break; fi
  done
  [ -z "$NEW" ] && echo "!! SystemUI pid 未变化，仍需人工确认"
  sleep 8
  echo "===== 验证 ====="
  "$ADB" shell "su -c 'sh /data/local/tmp/bh_verify.sh'" 2>&1 | tr -d '\r'
fi
