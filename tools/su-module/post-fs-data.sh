#!/system/bin/sh
# 确保 overlay 出来的 su 可执行。
# KernelSU 的 overlay 有时会保留源文件权限，这里显式修一次。
MODDIR=${0%/*}
chmod 755 "$MODDIR/system/bin/su" 2>/dev/null
# overlay 挂载后 /system/bin/su 指向模块里的文件，也修一次
chmod 755 /system/bin/su 2>/dev/null || true
