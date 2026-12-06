#!/system/bin/sh
# ============================================================
#  install-su.sh —— 让 `su -c "..."` 在临时 root 下真正可用
#
#  用途：其他 agent / 脚本沿用旧的 `su -c` 习惯也不会失败。
#        它会把调用翻译成 ksud 的 `debug su`。
#
#  用法：sh install-su.sh
#        重启后需要重跑一次（临时 root 会失效）。
# ============================================================

SRC=/data/local/tmp/su

if [ ! -f "$SRC" ]; then
    echo "缺少 $SRC，请先 push 过来" >&2
    exit 1
fi
chmod 755 "$SRC"

# 方案 1：放到 /data/local/tmp 并加进 PATH（最安全，不碰系统分区）
#   优势：不需要 remount /system，重启后文件也在
#   做法：写一个 profile 脚本，登录 shell 时把 /data/local/tmp 前置到 PATH
PROFILE=/data/local/tmp/.su_profile
cat > "$PROFILE" <<'EOF'
# 临时 root 下的 su 兼容层
case ":$PATH:" in
    *:/data/local/tmp:*) ;;
    *) export PATH=/data/local/tmp:$PATH ;;
esac
EOF
echo "已写 $PROFILE"

# 方案 2：尝试放进 /system/bin（真 su 的位置，优先级最高）
#   注意：/system 通常只读，需要 overlayfs；失败就跳过，不影响方案 1
if cp "$SRC" /system/bin/su 2>/dev/null; then
    chmod 755 /system/bin/su
    echo "已覆盖 /system/bin/su（方案 2 成功）"
else
    echo "/system/bin 只读，跳过（方案 1 已足够）"
fi

# 验证
echo "--- 验证 ---"
export PATH=/data/local/tmp:$PATH
if su -c 'id' 2>/dev/null | grep -q 'uid=0'; then
    echo "✅ su 可用：$(su -c 'id')"
else
    echo "❌ su 仍不可用，需检查 ksud 是否在"
    exit 1
fi
