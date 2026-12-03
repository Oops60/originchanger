#!/bin/bash
# BatteryHollow 框架层修复脚本（Vector 已删除 / 改用 Zygisk Next 1.5.2 + LSPosed 2.2.1）
#
# 背景：旧 tools/deploy.sh 整套依赖 /data/adb/modules/zygisk_vector/cli，
#       Vector 被删后 db backup / restore / modules enable / scope add 全部不存在。
#       本脚本不依赖任何框架 cli，直接用 root + sqlite3 在线改配置库。
#
# 用法：
#   bash tools/fix-lsp.sh check    只读体检（框架/配置库/注入链/guard/日志）
#   bash tools/fix-lsp.sh fix      修库 + 清 guard（之后自己去 KSU 软重启）
#   bash tools/fix-lsp.sh          修库 + 重建 lspd daemon + 重启 SystemUI + 验证
#
# ⚠ 默认模式会重启 LSPosed daemon 和 SystemUI，但不会重启手机、不会影响临时 root。
set -uo pipefail
export MSYS_NO_PATHCONV=1

ADB=${ADB:-D:/Android_SDK/platform-tools/adb.exe}
ROOT=$(cd "$(dirname "$0")/.." && pwd)
ROOT_WIN=$(cd "$(dirname "$0")/.." && pwd -W)
MODE=${1:-full}
REMOTE=/data/local/tmp/bh-fix-lsp.sh
LOCAL="$ROOT/out/.deploy/bh-fix-lsp-dev.sh"
LOCAL_WIN="$ROOT_WIN/out/.deploy/bh-fix-lsp-dev.sh"

case "$MODE" in
  check|fix|full) ;;
  *) echo "用法: bash tools/fix-lsp.sh [check|fix|full]"; exit 2 ;;
esac

mkdir -p "$(dirname "$LOCAL")"

# 设备端脚本单独 push 执行：彻底避开 adb shell / su -c / SQL 三层引号嵌套
cat > "$LOCAL" <<'EOS'
#!/system/bin/sh
MODE=${1:-full}
PKG=com.vivo.batteryhollow
SCOPE=com.android.systemui
DB=/data/adb/lspd/config/modules_config.db
VDIR=/data/adb/modules/zygisk_vector
LDIR=/data/adb/modules/zygisk_lsposed
ZNDIR=/data/adb/modules/zygisksu
GUARDS="/data/user_de/0/com.android.systemui/batteryhollow.guard /data/data/com.android.systemui/batteryhollow.guard /data/user/0/com.android.systemui/batteryhollow.guard"

echo "=== 0) root ==="
id
id | grep -q uid=0 || { echo "STOP: 没有 root（临时 root 需要先弄好）"; exit 1; }

echo "=== 1) framework ==="
[ -f "$VDIR/cli" ]   && echo "VECTOR_CLI=yes"   || echo "VECTOR_CLI=no"
[ -f "$LDIR/lspctl" ] && echo "LSPCTL=yes"       || echo "LSPCTL=no"
[ -d "$ZNDIR" ]       && echo "ZYGISK_NEXT=yes"  || echo "ZYGISK_NEXT=no"
if [ -f "$LDIR/lspctl" ]; then "$LDIR/lspctl" status 2>&1 | head -12; fi
echo "-- processes --"
ps -A 2>/dev/null | grep -iE 'lspd|vectord|zn-daemon|zygisk' | head -12

echo "=== 2) apk / config db ==="
pm path "$PKG"
echo "SQLITE3=$(command -v sqlite3 2>/dev/null)"
NEWPATH=$(pm path "$PKG" | sed -n 's/^package://p' | head -1)
echo "NEWPATH=$NEWPATH"
if command -v sqlite3 >/dev/null 2>&1; then
  echo "-- modules --";        sqlite3 "$DB" "select module_pkg_name||'|'||apk_path from modules;" 2>&1
  echo "-- modules_state --";  sqlite3 "$DB" "select module_pkg_name||'|'||user_id||'|'||enabled from modules_state;" 2>&1
  echo "-- scope --";          sqlite3 "$DB" "select module_pkg_name||'|'||app_pkg_name||'|'||user_id from scope;" 2>&1
  echo "-- integrity --";      sqlite3 "$DB" "PRAGMA integrity_check;" 2>&1
else
  echo "NO_SQLITE3 — 无法安全在线改库"
fi

echo "=== 3) injection / guard / log ==="
SP=$(pidof com.android.systemui)
echo "SYSUI=$SP"
if [ -n "$SP" ]; then
  echo "sysui libzygisk count : $(grep -c libzygisk /proc/$SP/maps 2>/dev/null)"
  echo "sysui lsposed dex     : $(ls -l /proc/$SP/fd 2>/dev/null | grep -ci dex)"
fi
echo "-- guard --"
for g in $GUARDS; do ls -l "$g" 2>/dev/null; done
echo "-- lspd modules log --"
f=$(ls -t /data/adb/lspd/log/modules_*.log 2>/dev/null | head -1)
echo "FILE=$f"; cat "$f" 2>/dev/null | head -20
echo "-- recent module logcat --"
logcat -d -t 500 2>/dev/null | grep -iE 'batteryhollow|bh_|chargemode|stackedbars' | tail -8

if [ "$MODE" = "check" ]; then
  echo "=== CHECK DONE (未做任何修改) ==="
  exit 0
fi

echo "=== 4) backup + online fix ==="
if ! command -v sqlite3 >/dev/null 2>&1; then
  echo "STOP: 设备无 sqlite3，拒绝覆盖 WAL 主库"; exit 1
fi
if [ -z "$NEWPATH" ]; then echo "STOP: 取不到 APK 路径"; exit 1; fi
STAMP=$(date +%Y%m%d-%H%M%S)
cp "$DB" "/data/local/tmp/bh-db-backup-$STAMP.db" 2>/dev/null \
  && echo "BACKUP=/data/local/tmp/bh-db-backup-$STAMP.db"
sqlite3 "$DB" "INSERT OR IGNORE INTO modules(module_pkg_name,apk_path) VALUES('$PKG','$NEWPATH'); UPDATE modules SET apk_path='$NEWPATH' WHERE module_pkg_name='$PKG';" 2>&1
sqlite3 "$DB" "INSERT OR REPLACE INTO modules_state(module_pkg_name,user_id,enabled,scope_request_blocked) VALUES('$PKG',0,1,0);" 2>&1
sqlite3 "$DB" "INSERT OR IGNORE INTO scope(module_pkg_name,app_pkg_name,user_id) VALUES('$PKG','$SCOPE',0);" 2>&1
for g in $GUARDS; do rm -f "$g"; done
echo "-- after --"
sqlite3 "$DB" "select module_pkg_name||'|'||apk_path from modules where module_pkg_name='$PKG';" 2>&1
sqlite3 "$DB" "select module_pkg_name||'|'||enabled from modules_state where module_pkg_name='$PKG';" 2>&1
sqlite3 "$DB" "select module_pkg_name||'|'||app_pkg_name from scope where module_pkg_name='$PKG';" 2>&1

if [ "$MODE" = "fix" ]; then
  echo "=== FIX DONE ==="
  echo "请去 KSU 管理器点一次「软重启」：会重跑 service.sh 重建 LSPosed daemon。"
  echo "（换框架 / late-load 临时 root 之后，这一步是必须的；整机关机重启会丢临时 root）"
  exit 0
fi

echo "=== 5) 重建 LSPosed daemon ==="
if [ -f "$LDIR/lspctl" ]; then "$LDIR/lspctl" stop 2>&1 | head -3; fi
OLDD=$(pidof lspd)
echo "LSPD_OLD=$OLDD"
[ -n "$OLDD" ] && kill -9 $OLDD
sleep 1
cd "$LDIR" || { echo "STOP: $LDIR 不存在"; exit 1; }
nohup ./daemon --force </dev/null >/dev/null 2>&1 &
NEWD=""
for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
  sleep 1
  NEWD=$(pidof lspd)
  [ -n "$NEWD" ] && [ "$NEWD" != "$OLDD" ] && break
done
echo "LSPD_NEW=$NEWD"
ps -A 2>/dev/null | grep -iE 'lspd|zn-' | head -8

echo "=== 6) 重启 SystemUI ==="
logcat -c 2>/dev/null
OLD=$(pidof com.android.systemui)
echo "SYSUI_OLD=$OLD"
[ -n "$OLD" ] && kill -9 $OLD
NEW=""
for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25; do
  sleep 1
  NEW=$(pidof com.android.systemui)
  [ -n "$NEW" ] && [ "$NEW" != "$OLD" ] && break
done
echo "SYSUI_NEW=$NEW"
sleep 6
echo "-- 模块日志 --"
logcat -d -t 1000 2>/dev/null | grep -iE 'batteryhollow|bh_|chargemode|stackedbars|onModuleLoaded' | tail -15
echo "-- guard（应为空或 mtime 更新）--"
for g in $GUARDS; do ls -l "$g" 2>/dev/null; done
echo "-- lspd modules log（应有内容）--"
g=$(ls -t /data/adb/lspd/log/modules_*.log 2>/dev/null | head -1)
echo "FILE=$g"; cat "$g" 2>/dev/null | head -20
echo "=== FULL DONE ==="
echo "若模块日志仍为空：去 KSU 管理器点「软重启」，或整机关机重启后重新弄临时 root。"
EOS

"$ADB" devices >/dev/null 2>&1 || { echo "adb 不可用: $ADB"; exit 1; }
state=$("$ADB" get-state 2>/dev/null | tr -d '\r')
[ "$state" = "device" ] || { echo "设备未在线（adb devices 看不到，vivo USB 易掉线，重插一下）"; exit 1; }

"$ADB" push "$LOCAL_WIN" "$REMOTE" >/dev/null || { echo "push 失败 (LOCAL_WIN=$LOCAL_WIN)"; exit 1; }
echo "===== fix-lsp mode=$MODE ====="
"$ADB" shell "su -c 'sh $REMOTE $MODE'" 2>&1 | tr -d '\r'
