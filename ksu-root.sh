#!/system/bin/sh
# ksu-root.sh ?? ?? SukiSU Nova ? ksud ??? root???? su / ????? root?
#
# ??: sh /data/local/tmp/ksu-root.sh "??"
#       sh /data/local/tmp/ksu-root.sh "ls -la /data/adb"
#
# ??: SukiSU Nova ? ksud ????? lib*.so ???? APK ? lib ????
#       ?? `debug su` ?????? u:r:ksu:s0 ? root shell??????????
#       ?????? /system/bin/su???????????? root ? execve ?????
#
# ????: ??????? = su ???Nova ?????????
#           ?? --version ?? "ksud x.y.z" ???

find_ksud() {
    apk=$(pm path com.sukisu.nova 2>/dev/null | head -1 | sed 's/^package://')
    [ -n "$apk" ] || return 1
    base=$(dirname "$apk")
    for cand in "$base/lib/arm64" "$base/lib/arm64-v8a" "$base/lib"; do
        # ??????>= 1MB ????? ksud?
        for f in "$cand"/lib*.so; do
            [ -f "$f" ] || continue
            sz=$(stat -c %s "$f" 2>/dev/null || echo 0)
            [ "$sz" -gt 1000000 ] || continue
            if "$f" --version 2>/dev/null | grep -q "^ksud"; then
                echo "$f"; return 0
            fi
        done
    done
    return 1
}

KS=$(find_ksud)
if [ -z "$KS" ]; then echo "ERROR: ksud not found (SukiSU Nova installed?)" >&2; exit 1; fi
if [ $# -eq 0 ]; then
    echo "usage: sh $0 \"command\"" >&2
    echo "ksud: $KS" >&2
    "$KS" --version >&2
    exit 2
fi

printf '%s\n' "$*" | "$KS" debug su