#!/bin/bash
# BatteryHollow 安全部署（iQOO / Vector 框架）
#
# 目标：推送新 APK 时
#   1) 模块不掉 —— 全程不杀 vectord；配置库用框架自己的 `cli db restore` 原子替换
#   2) 手机不死机 —— 只重启一次 SystemUI，失败自动回滚，绝不反复 kill
#
# 用法：
#   bash deploy.sh                 正常部署（安装 + 修库 + 重启 SystemUI + 自检）
#   bash deploy.sh --no-ui         只安装并修库，不重启 SystemUI
#   bash deploy.sh --restart-ui    只重启 SystemUI（不安装）
#   bash deploy.sh --status        只体检，不改任何东西
#   bash deploy.sh --ensure        开机后恢复检查：自动拉起 vectord + 注入链/模块状态
#   bash deploy.sh --rollback DIR  回滚到某个备份目录（backups/*）
#   bash deploy.sh --wifi=IP:PORT   无线调试部署（先 adb connect，再走完整流程）
#   bash deploy.sh --force-ui      设备锁屏时也强制重启 SystemUI
#
# 环境变量：
#   ADB_SERIAL=xxxx   多设备时指定序列号（--wifi 会自动设置，无需手填）
#   ADB=...           覆盖 adb 路径
set -uo pipefail
export MSYS_NO_PATHCONV=1

ADB=${ADB:-/d/Android_SDK/platform-tools/adb.exe}
ROOT=$(cd "$(dirname "$0")/.." && pwd -W 2>/dev/null | head -n 1)
[ -n "$ROOT" ] || ROOT=$(cd "$(dirname "$0")/.." && pwd)
APK="$ROOT/out/BatteryHollow.apk"
PKG=com.vivo.batteryhollow
SCOPE=com.android.systemui
VDIR=/data/adb/modules/zygisk_vector
TMPD=/data/local/tmp
WORK="$ROOT/out/.deploy"
# 备份放在 out/ 之外：build.ps1 每次都会清空 out/，回滚点不能跟着一起没
BACKUP_ROOT="$ROOT/backups"
# 装载守卫（模块自己写的崩溃循环计数），由 deploy 清理，正常情况下应为空
GUARD_PATHS="/data/user_de/0/com.android.systemui/batteryhollow.guard /data/data/com.android.systemui/batteryhollow.guard"

MODE=deploy
FORCE_UI=0
ROLLBACK_DIR=
NO_ROLLBACK=0
WIFI_TARGET=

for arg in "$@"; do
  case "$arg" in
    --status)      MODE=status ;;
    --ensure)      MODE=ensure ;;
    --restart-ui)  MODE=restart ;;
    --no-ui)       MODE=install-only ;;
    --force-ui)    FORCE_UI=1 ;;
    --no-rollback) NO_ROLLBACK=1 ;;
    --rollback)    MODE=rollback ;;
    --rollback=*)  MODE=rollback; ROLLBACK_DIR="${arg#*=}" ;;
    --wifi=*)      WIFI_TARGET="${arg#*=}" ;;
    -h|--help)
      awk 'NR>1 && /^set -/{exit} NR>1{sub(/^# ?/,""); print}' "$0"
      exit 0 ;;
    *)
      if [ "$MODE" = rollback ] && [ -z "$ROLLBACK_DIR" ]; then
        ROLLBACK_DIR="$arg"
      else
        echo "未知参数: $arg"; exit 2
      fi ;;
  esac
done

# ---------------- 输出 ----------------
say()  { printf '\n\033[36m== %s\033[0m\n' "$*"; }
ok()   { printf '   \033[32m[OK]\033[0m %s\n' "$*"; }
info() { printf '   [--] %s\n' "$*"; }
warn() { printf '   \033[33m[!!]\033[0m %s\n' "$*"; }
die()  { printf '\n\033[31m[FAIL] %s\033[0m\n' "$*" >&2; exit 1; }

# ---------------- adb 封装 ----------------
ADB_ARGS=()
[ -n "${ADB_SERIAL:-}" ] && ADB_ARGS=(-s "$ADB_SERIAL")

# 无线调试（开发者选项「无线调试」，Android 11+）：先 connect，再把所有
# 后续 adb 命令钉到该设备。本机常有模拟器在线，不钉住会误连/多设备报错。
if [ -n "$WIFI_TARGET" ]; then
  WRES=$("$ADB" connect "$WIFI_TARGET" 2>&1 | tr -d '\r')
  grep -qi "connected" <<< "$WRES" || die "无线连接失败：$WRES"
  ok "无线已连接：$WIFI_TARGET"
  [ -z "${ADB_SERIAL:-}" ] && ADB_ARGS=(-s "$WIFI_TARGET")
fi

adb() { timeout 90 "$ADB" "${ADB_ARGS[@]}" "$@"; }

# adb shell '<cmd>'（shell 身份）
run_sh() { adb shell "$1" 2>&1 | tr -d '\r'; }
# adb shell 'su -c "<cmd>"'
run_su() { timeout 120 "$ADB" "${ADB_ARGS[@]}" shell "su -c \"$1\"" 2>&1 | tr -d '\r'; }

pid_of() { run_sh "pidof $1" | tr -d ' \n'; }

# Vector CLI（慢，每次 app_process 启动约 1~3s）
cli() { run_su "cd $VDIR && ./cli $*"; }

need_device() {
  adb get-state >/dev/null 2>&1 || die "设备未连接（adb devices 看不到）"
  local s
  s=$(adb get-state 2>/dev/null | tr -d '\r')
  [ "$s" = device ] || die "设备状态不是 device（当前：$s）"
}

need_root() {
  local id
  id=$(run_su "id")
  grep -q "uid=0" <<< "$id" || die "root 不可用：$id"
}

# ---------------- 框架状态 ----------------
ensure_vector() {
  local pid
  pid=$(pid_of vectord)
  if [ -z "$pid" ]; then
    warn "vectord 未运行（此时重启 SystemUI 必掉模块，先拉起）"
    # 与已知可用的 restore_lsp.sh 完全一致：必须 cd 到模块目录
    run_su "cd $VDIR && nohup /system/bin/app_process -Djava.class.path=$VDIR/daemon.apk /system/bin --nice-name=vectord org.matrix.vector.daemon.VectorDaemon >/dev/null 2>&1 &" >/dev/null
    local i
    for i in $(seq 1 20); do
      sleep 1
      pid=$(pid_of vectord)
      [ -n "$pid" ] && break
    done
  fi
  [ -n "$pid" ] || return 1
  ok "vectord pid=$pid"

  # CLI 不可用时，后面所有 db 操作都会失败；宁可现在停，也不要装完 APK 停在中途
  local st
  st=$(cli "status")
  if [ -z "$st" ] || grep -qiE "No vector module path|Permission denied|Exception" <<< "$st"; then
    warn "Vector CLI 不可用：$(head -2 <<< "$st" | tr '\n' ' ')"
    return 1
  fi
  return 0
}

# zygote 是否带着 Zygisk 注入。临时 root 环境下每次开机都可能缺席
#（zygisksu 的 boot 脚本没跑），这时装新 APK 也不会生效——必须先重启手机。
zygote_injected() {
  local z n
  for z in $(run_su "pidof zygote64 zygote" | tr ' ' '\n' | tr -d '\r'); do
    [ -n "$z" ] || continue
    n=$(run_su "grep -c libzygisk /proc/$z/maps" 2>/dev/null | tr -dc '0-9')
    if [ "${n:-0}" -gt 0 ]; then
      ok "zygote($z) 已带 libzygisk"
      return 0
    fi
  done
  return 1
}

# 装新 APK 前的注入链检查：注入链断了就绝不往下走
#（否则旧 APK 路径被 pm 删掉、模块又进不来，白折腾一轮）
need_injection() {
  if zygote_injected; then return 0; fi
  die "Zygisk 本次开机未生效（zygote 无 libzygisk，zygisksu 的 boot 脚本没跑）。
     这是临时 root 的常见状态：装了也不会注入。请先重启手机让完整 boot 流程跑一遍，
     开机解锁后跑 bash tools/deploy.sh --ensure 确认，再部署。"
}

# ---------------- 装载守卫 ----------------
# 模块在 SystemUI 每次装载时 +1，180s 内第 4 次会自动放弃接管（防崩溃循环）。
# 这里只负责「读」和「清」，判断逻辑全在模块里（手机离线也能自愈）。
guard_raw() {
  local p out
  for p in $GUARD_PATHS; do
    out=$(run_su "cat $p 2>/dev/null" | tr -d '\r')
    [ -n "$out" ] && { echo "$out"; return 0; }
  done
  return 1
}

guard_clear() {
  run_su "rm -f $GUARD_PATHS" >/dev/null 2>&1
}

guard_report() {
  local raw
  if raw=$(guard_raw); then
    warn "装载守卫有记录：$raw（180s 内第 4 次装载会主动放弃接管）"
    info "正常部署会自动清掉；也可手动：rm -f $GUARD_PATHS"
  else
    ok "装载守卫无记录（SystemUI 没在重复加载模块）"
  fi
}

# ---------------- 数据库 ----------------
db_snapshot() { # $1 = 本地目标文件
  local remote="$TMPD/bh-db-snap.db"
  run_su "rm -f $remote; cd $VDIR && ./cli db backup $remote; chmod 644 $remote" >/dev/null 2>&1
  adb pull "$remote" "$1" >/dev/null 2>&1
  [ -s "$1" ]
}

db_get_path() {
  local f="$WORK/db-read.db"
  mkdir -p "$WORK"
  db_snapshot "$f" || return 1
  python - "$f" "$PKG" <<'PY'
import sqlite3, sys
con = sqlite3.connect(sys.argv[1])
row = con.execute("select apk_path from modules where module_pkg_name=?", (sys.argv[2],)).fetchone()
con.close()
print(row[0] if row else "")
PY
}

db_set_path() { # $1 = 新的 apk 绝对路径
  local newpath="$1"
  local f="$WORK/db-edit.db"
  mkdir -p "$WORK"
  db_snapshot "$f" || { warn "读取配置库失败"; return 1; }
  # 保留一份未改动的快照：restore 是「删掉旧库再覆盖」，万一失败用它兜底，
  # 至少不会把框架的库弄丢（那会连累所有模块）
  cp "$f" "$WORK/db-pristine.db" 2>/dev/null || true

  python - "$f" "$PKG" "$newpath" <<'PY' || return 1
import sqlite3, sys
db, pkg, apk = sys.argv[1], sys.argv[2], sys.argv[3]
con = sqlite3.connect(db)
row = con.execute("select apk_path from modules where module_pkg_name=?", (pkg,)).fetchone()
if not row:
    con.execute("insert into modules (module_pkg_name, apk_path, enabled) values (?,?,1)", (pkg, apk))
con.execute("update modules set apk_path=? where module_pkg_name=?", (apk, pkg))
con.commit()
got = con.execute("select apk_path from modules where module_pkg_name=?", (pkg,)).fetchone()[0]
chk = con.execute("pragma integrity_check").fetchone()[0]
con.close()
print("db:", got, "| integrity:", chk)
sys.exit(0 if got == apk and chk == "ok" else 1)
PY

  local remote="$TMPD/bh-db-new.db"
  adb push "$f" "$remote" >/dev/null || { warn "推送配置库失败"; return 1; }
  run_su "chmod 644 $remote" >/dev/null 2>&1

  # 关键：用框架自己的 restore（会 close DB -> 覆盖 -> 刷新状态），不杀 daemon
  local out
  out=$(run_su "cd $VDIR && ./cli db restore $remote")
  grep -qiE "restored|success" <<< "$out" || warn "cli db restore 输出：$(echo "$out" | head -2 | tr '\n' ' ')"
  # restore 会重建文件，权限按框架约定收回 root:root 660
  run_su "chown root:root /data/adb/lspd/config/modules_config.db 2>/dev/null; chmod 660 /data/adb/lspd/config/modules_config.db 2>/dev/null" >/dev/null
  sleep 1

  local got
  got=$(db_get_path)
  if [ "$got" != "$newpath" ]; then
    warn "回读配置库不一致：$got"
    if [ -s "$WORK/db-pristine.db" ]; then
      warn "用未改动快照把配置库恢复成可用状态"
      adb push "$WORK/db-pristine.db" "$TMPD/bh-db-pristine.db" >/dev/null 2>&1
      run_su "chmod 644 $TMPD/bh-db-pristine.db" >/dev/null 2>&1
      run_su "cd $VDIR && ./cli db restore $TMPD/bh-db-pristine.db" >/dev/null 2>&1
      run_su "chown root:root /data/adb/lspd/config/modules_config.db 2>/dev/null; chmod 660 /data/adb/lspd/config/modules_config.db 2>/dev/null" >/dev/null
    fi
    return 1
  fi
  return 0
}

# ---------------- SystemUI ----------------
is_locked() {
  local d
  d=$(run_sh "dumpsys window policy" 2>/dev/null)
  grep -qE "showing=true" <<< "$d" && return 0
  d=$(run_sh "dumpsys window" 2>/dev/null)
  grep -qE "mDreamingLockscreen=true|mShowingLockscreen=true" <<< "$d" && return 0
  return 1
}

screen_off() {
  local d
  d=$(run_sh "dumpsys power" 2>/dev/null)
  grep -q "mWakefulness=Asleep" <<< "$d"
}

# 只重启一次；失败不重复 kill（反复 kill 才是黑屏/像死机的来源）
restart_systemui() {
  local old new i
  # 双保险：daemon 不在就绝不重启 SystemUI（新进程不会被注入 = 模块掉）
  if [ -z "$(pid_of vectord)" ]; then
    warn "vectord 不在运行，拒绝重启 SystemUI"
    return 1
  fi
  old=$(pid_of com.android.systemui)
  [ -n "$old" ] && info "SystemUI 旧 pid=$old" || warn "SystemUI 当前未运行"

  # 清空日志，这样「模块是否加载」只反映这次重启
  run_su "logcat -c" >/dev/null 2>&1

  if [ -n "$old" ]; then
    run_su "kill -9 $old" >/dev/null 2>&1
  fi

  new=""
  for i in $(seq 1 45); do
    sleep 1
    new=$(pid_of com.android.systemui)
    if [ -n "$new" ] && [ "$new" != "$old" ]; then
      break
    fi
  done

  if [ -z "$new" ] || [ "$new" = "$old" ]; then
    warn "SystemUI 45s 内没有起来，尝试拉起一次 SystemUIService"
    run_su "am startservice -n com.android.systemui/.SystemUIService" >/dev/null 2>&1
    for i in $(seq 1 20); do
      sleep 1
      new=$(pid_of com.android.systemui)
      [ -n "$new" ] && [ "$new" != "$old" ] && break
    done
  fi

  [ -n "$new" ] && [ "$new" != "$old" ] || { warn "SystemUI 仍未恢复"; return 1; }
  ok "SystemUI 新 pid=$new"

  sleep 5
  local now
  now=$(pid_of com.android.systemui)
  if [ "$now" != "$new" ]; then
    warn "SystemUI 又换了 pid（$new -> $now），疑似崩溃循环"
    return 1
  fi

  local crash
  crash=$(run_su "logcat -d -b crash -t 400" 2>/dev/null | grep -c "com.android.systemui")
  if [ "${crash:-0}" -gt 0 ]; then
    warn "crash 缓冲区里有 $crash 条 SystemUI 崩溃"
    run_su "logcat -d -b crash -t 400" | grep -m3 -A3 "com.android.systemui" | sed 's/^/      /'
    return 1
  fi

  local inj
  inj=$(run_su "grep -c libzygisk /proc/$new/maps" 2>/dev/null | tr -dc '0-9')
  if [ "${inj:-0}" -gt 0 ]; then
    ok "SystemUI 已被 Zygisk 注入（libzygisk x$inj）"
  else
    warn "SystemUI 未看到 libzygisk 注入"
  fi

  local logs
  logs=$(run_su "logcat -d -t 800 -s BatteryHollow" 2>/dev/null)
  if grep -q "onModuleLoaded" <<< "$logs"; then
    ok "模块已在新进程里加载（onModuleLoaded）"
  else
    warn "日志里没看到 onModuleLoaded（可能被日志缓冲覆盖）"
  fi
  return 0
}

# ---------------- 回滚 ----------------
rollback_to() {
  local dir="$1"
  [ -d "$dir" ] || dir="$ROOT/$dir"     # 允许传相对路径（backups/xxx）
  [ -f "$dir/old-base.apk" ] || die "备份目录里没有 old-base.apk：$dir"
  # 先确认框架活着：daemon 死了的话，装完旧 APK 也重启不了 UI，
  # 反而会把正在用的新 APK 路径删掉
  ensure_vector || die "vectord 起不来，停止回滚（先跑 tools/restore_lsp.sh）"
  say "回滚到 $dir"
  adb push "$dir/old-base.apk" "$TMPD/BH-old.apk" >/dev/null || die "推送旧 APK 失败"
  local res
  res=$(run_su "pm install -r -t $TMPD/BH-old.apk" | tail -2)
  grep -q "Success" <<< "$res" || die "旧 APK 安装失败：$res"
  local p
  p=$(run_sh "pm path $PKG" | sed -n 's/^package://p' | head -1)
  [ -n "$p" ] || die "回滚后取不到 apk 路径"
  ok "旧 APK：$p"
  db_set_path "$p" || die "回滚时配置库更新失败"
  ok "配置库已指回旧 APK"
  guard_clear
  restart_systemui || die "回滚后 SystemUI 未能稳定运行，请手动重启整机"
  ok "回滚完成"
}

# ---------------- 体检 ----------------
do_status() {
  say "设备"
  info "$(adb shell getprop ro.product.model 2>/dev/null | tr -d '\r') / Android $(adb shell getprop ro.build.version.release 2>/dev/null | tr -d '\r')"
  info "root: $(run_su id | head -1)"

  say "框架"
  local vp
  vp=$(pid_of vectord)
  [ -n "$vp" ] && ok "vectord pid=$vp" || warn "vectord 未运行（模块不会注入）"
  echo "$(cli status 2>&1 | head -6)" | sed 's/^/      /'
  echo "$(cli modules ls 2>&1 | grep -i -A1 -B1 batteryhollow)" | sed 's/^/      /'
  echo "$(cli scope ls $PKG 2>&1 | head -6)" | sed 's/^/      /'

  say "模块与配置库"
  local pm_path db_path
  pm_path=$(run_sh "pm path $PKG" | sed -n 's/^package://p' | head -1)
  info "已安装：${pm_path:-<未安装>}"
  db_path=$(db_get_path 2>/dev/null)
  info "配置库：${db_path:-<读取失败>}"
  [ -n "$pm_path" ] && [ "$pm_path" = "$db_path" ] && ok "路径一致" || warn "路径不一致（模块会被跳过）"
  guard_report

  say "SystemUI"
  local sp
  sp=$(pid_of com.android.systemui)
  if [ -n "$sp" ]; then
    ok "pid=$sp"
    local inj
    inj=$(run_su "grep -c libzygisk /proc/$sp/maps" 2>/dev/null | tr -dc '0-9')
    [ "${inj:-0}" -gt 0 ] && ok "libzygisk 注入 x$inj" || warn "未见 libzygisk"
    run_su "logcat -d -t 300 -s BatteryHollow" 2>/dev/null | tail -8 | sed 's/^/      /'
  else
    warn "SystemUI 未运行"
  fi
}

# ---------------- 主流程 ----------------
say "0) 预检"
need_device
ok "设备在线"
need_root
ok "root 可用"

# 2026-11-09：Vector 模块已被用户删除，换成 Zygisk Next 1.5.2 + LSPosed 2.2.1。
# 本脚本所有 db / modules / scope 操作都走 $VDIR/cli，缺了会静默失败并可能
# 在「装完新 APK、旧路径已失效」的状态下停住。这里提前拦住，指到新脚本。
CLI_PRESENT=$(run_su "test -f $VDIR/cli && echo yes || echo no" | tr -d '\r\n')
if [ "$CLI_PRESENT" != "yes" ]; then
  die "Vector 已移除（$VDIR/cli 不存在），本脚本是 Vector 专用。
     请改用框架无关版：bash tools/fix-lsp.sh [check|fix|full]
     （直接用 sqlite3 在线修 /data/adb/lspd/config/modules_config.db）"
fi

if [ "$MODE" = status ]; then
  do_status
  exit 0
fi

# 开机后恢复检查（临时 root 场景）：拉起 vectord + 全面报告，不改配置不装东西
if [ "$MODE" = ensure ]; then
  say "开机恢复检查"
  ensure_vector || die "vectord 拉不起来（先确认 root：adb shell su -c id）"
  if zygote_injected; then
    :
  else
    warn "Zygisk 本次开机未生效（zygote 无 libzygisk）—— 模块不会注入"
    warn "修复方式：重启一次手机（重启后 zygisksu 自会注入，vectord 由 service.sh 自动拉起）"
  fi
  guard_report
  sp=$(pid_of com.android.systemui)
  if [ -n "$sp" ]; then
    inj=$(run_su "grep -c libzygisk /proc/$sp/maps" 2>/dev/null | tr -dc '0-9')
    [ "${inj:-0}" -gt 0 ] && ok "SystemUI($sp) 已注入 (x$inj)" || warn "SystemUI($sp) 未注入"
    run_su "logcat -d -t 200 -s BatteryHollow" 2>/dev/null | tail -5 | sed 's/^/      /'
  else
    warn "SystemUI 未运行"
  fi
  exit 0
fi

# 屏幕关着先唤醒；锁屏时不要在「已装新 APK、旧路径被删」的状态下停留
if screen_off; then
  info "屏幕关闭，先唤醒"
  run_su "input keyevent 224" >/dev/null 2>&1
  sleep 1
fi
if is_locked && [ "$FORCE_UI" = 0 ]; then
  die "设备处于锁屏：先解锁再部署（或加 --force-ui）。现在装完无法重启 SystemUI，旧 APK 路径会被删除，状态栏可能异常"
fi

ensure_vector || die "vectord 起不来：先跑 tools/restore_lsp.sh 再部署（此时绝对不能重启 SystemUI）"

# 临时 root 场景的注入链门槛：Zygisk 没生效时，deploy 直接停（今天踩过的坑），
# rollback/restart 继续但明确告知后果
if [ "$MODE" = deploy ]; then
  need_injection
elif [ "$MODE" = rollback ]; then
  zygote_injected || warn "Zygisk 本次开机未生效：回滚照常进行，但旧模块也不会注入（手机会回到无模块的默认状态）"
else
  zygote_injected || warn "Zygisk 本次开机未生效：重启 SystemUI 后模块不会加载"
fi

if [ "$MODE" = rollback ]; then
  [ -n "$ROLLBACK_DIR" ] || die "用法：deploy.sh --rollback backups/20250101-120000"
  rollback_to "$ROLLBACK_DIR"
  exit $?
fi

if [ "$MODE" = restart ]; then
  if is_locked && [ "$FORCE_UI" = 0 ]; then
    warn "设备处于锁屏状态，跳过（解锁后跑 --restart-ui，或加 --force-ui）"
    exit 3
  fi
  restart_systemui || die "SystemUI 重启失败"
  exit 0
fi

[ -f "$APK" ] || die "APK 不存在：$APK"

STAMP=$(date +%Y%m%d-%H%M%S)
BACKUP="$BACKUP_ROOT/$STAMP"
mkdir -p "$BACKUP" "$WORK"

say "1) 备份当前版本（可回滚）"
OLD_PATH=$(run_sh "pm path $PKG" | sed -n 's/^package://p' | head -1)
if [ -n "$OLD_PATH" ]; then
  run_su "cp $OLD_PATH $TMPD/bh-old.apk && chmod 644 $TMPD/bh-old.apk" >/dev/null 2>&1
  adb pull "$TMPD/bh-old.apk" "$BACKUP/old-base.apk" >/dev/null 2>&1
  [ -s "$BACKUP/old-base.apk" ] && ok "旧 APK -> $BACKUP/old-base.apk" || warn "旧 APK 备份失败"
  info "旧路径：$OLD_PATH"
else
  warn "模块尚未安装，无法备份旧版本"
fi
if db_snapshot "$BACKUP/modules_config.db"; then
  ok "配置库 -> $BACKUP/modules_config.db"
else
  warn "配置库备份失败（继续，但这次不要回滚）"
fi
printf 'old_path=%s\nstamp=%s\n' "${OLD_PATH:-}" "$STAMP" > "$BACKUP/meta.txt"

say "2) 安装新 APK"
adb push "$APK" "$TMPD/BH.apk" >/dev/null || die "推送 APK 失败"
RES=$(run_su "pm install -r -t --dexopt-compiler-filter verify $TMPD/BH.apk")
if ! grep -q "Success" <<< "$RES"; then
  warn "带 dexopt 参数安装失败，退回普通安装：$(echo "$RES" | head -2 | tr '\n' ' ')"
  RES=$(run_su "pm install -r -t $TMPD/BH.apk")
fi
grep -q "Success" <<< "$RES" || die "安装失败：$(echo "$RES" | head -3 | tr '\n' ' ')"
ok "pm install Success"

NEW_PATH=$(run_sh "pm path $PKG" | sed -n 's/^package://p' | head -1)
[ -n "$NEW_PATH" ] || die "安装后取不到 apk 路径"
ok "新路径：$NEW_PATH"

REMOTE_SIZE=$(run_su "stat -c %s $NEW_PATH" | tr -dc '0-9')
LOCAL_SIZE=$(stat -c %s "$APK" 2>/dev/null || echo 0)
if [ "${REMOTE_SIZE:-0}" = "${LOCAL_SIZE:-1}" ]; then
  ok "APK 大小一致（$LOCAL_SIZE B）"
else
  warn "APK 大小不一致：设备 $REMOTE_SIZE / 本地 $LOCAL_SIZE"
fi

say "3) 同步框架配置库（不杀 vectord）"
cli "modules enable $PKG" >/dev/null 2>&1   # 确保 modules 表里有这一行
CUR_DB=$(db_get_path)
if [ "$CUR_DB" = "$NEW_PATH" ]; then
  ok "框架已自动指向新路径，无需改库"
else
  info "配置库：${CUR_DB:-<空>}"
  info "改为：$NEW_PATH"
  if db_set_path "$NEW_PATH"; then
    ok "配置库已更新并通过回读校验"
  else
    if [ "$NO_ROLLBACK" = 0 ] && [ -s "$BACKUP/old-base.apk" ]; then
      warn "配置库更新失败，自动回滚"
      rollback_to "$BACKUP"
    fi
    die "配置库更新失败"
  fi
fi

say "4) 模块启用状态与作用域"
cli "modules enable $PKG" >/dev/null 2>&1
MLS=$(cli "modules ls")
if grep -qi "batteryhollow" <<< "$MLS"; then
  ok "模块在列表中"
else
  warn "模块不在 modules ls 输出里（框架可能没识别到，检查 java_init.list）"
fi
SCL=$(cli "scope ls $PKG")
if grep -q "$SCOPE" <<< "$SCL"; then
  ok "作用域包含 $SCOPE"
else
  info "补加作用域 $SCOPE"
  cli "scope add $PKG $SCOPE" >/dev/null 2>&1
  SCL=$(cli "scope ls $PKG")
  grep -q "$SCOPE" <<< "$SCL" && ok "作用域已补上" || warn "作用域补加失败"
fi

if [ "$MODE" = install-only ]; then
  say "完成（按 --no-ui 跳过重启）"
  warn "注意：新 APK 已安装、旧路径已删除。重启 SystemUI 之前，旧进程可能报类加载错误，尽量马上执行下一步"
  info "解锁后执行：bash tools/deploy.sh --restart-ui"
  exit 0
fi

say "5) 重启 SystemUI（只一次）"
if is_locked && [ "$FORCE_UI" = 0 ]; then
  warn "设备锁屏中：现在重启容易看到黑屏/锁屏异常，已跳过"
  info "解锁后执行：bash tools/deploy.sh --restart-ui"
  exit 3
fi
if screen_off; then
  info "屏幕关闭，先唤醒"
  run_su "input keyevent 224" >/dev/null 2>&1
  sleep 1
fi

# 再次确认框架活着，否则绝不动 SystemUI
ensure_vector || die "vectord 掉了，已停止（不要重启 SystemUI）"

# 新进程装载前清掉守卫计数，给新构建一次公平的机会
#（否则上一次崩溃循环的旧计数可能让新进程直接放弃接管，看起来像「模块掉了」）
guard_clear

if restart_systemui; then
  say "完成"
  ok "APK：$NEW_PATH"
  ok "备份：$BACKUP"
  info "屏幕上应看到：状态栏正常、信号为四感叹号、电池矢量图标"
  exit 0
fi

if [ "$NO_ROLLBACK" = 1 ] || [ ! -s "$BACKUP/old-base.apk" ]; then
  die "SystemUI 自检失败，且没有可用回滚（检查 logcat -b crash）"
fi

warn "自检失败，5 秒后自动回滚（Ctrl-C 可取消）"
sleep 5
rollback_to "$BACKUP" || die "回滚也失败：请手动重启整机，或跑 tools/restore_lsp.sh"
say "已回到旧版本"
info "APK：$OLD_PATH"
info "备份保留在：$BACKUP"
exit 1
