package com.android.originchanger;

import android.graphics.Path;

/**
 * 极简 SVG path 解析器：只支持 SystemUI mobiledata 矢量用到的 M / L / H / V / C / Z。
 * 用于把 {@link SignalLabelPaths} 里的路径数据变成 android.graphics.Path，自己画标签。
 */
final class SvgPath {

    static Path parse(String d) {
        Path p = new Path();
        if (d == null) return p;
        Scanner sc = new Scanner(d);
        char cmd = 0;
        float cx = 0, cy = 0;
        while (sc.hasMore()) {
            sc.skipSep();
            if (!sc.hasMore()) break;
            char c = sc.peek();
            if (isCmd(c)) {
                cmd = c;
                sc.pos++;
                if (cmd == 'Z' || cmd == 'z') p.close();
                continue;
            }
            switch (cmd) {
                case 'M':
                    cx = sc.num(); cy = sc.num();
                    p.moveTo(cx, cy);
                    cmd = 'L';
                    break;
                case 'L':
                    cx = sc.num(); cy = sc.num();
                    p.lineTo(cx, cy);
                    break;
                case 'H':
                    cx = sc.num();
                    p.lineTo(cx, cy);
                    break;
                case 'V':
                    cy = sc.num();
                    p.lineTo(cx, cy);
                    break;
                case 'C': {
                    float x1 = sc.num(), y1 = sc.num();
                    float x2 = sc.num(), y2 = sc.num();
                    cx = sc.num(); cy = sc.num();
                    p.cubicTo(x1, y1, x2, y2, cx, cy);
                    break;
                }
                default:
                    return p;   // 不认识的命令：放弃剩余部分
            }
        }
        return p;
    }

    private static boolean isCmd(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    private static final class Scanner {
        final String s;
        final int n;
        int pos;

        Scanner(String s) { this.s = s; this.n = s.length(); }

        boolean hasMore() { return pos < n; }

        char peek() { return s.charAt(pos); }

        void skipSep() {
            while (pos < n) {
                char c = s.charAt(pos);
                if (c == ' ' || c == ',' || c == '\n' || c == '\r' || c == '\t') pos++;
                else break;
            }
        }

        float num() {
            skipSep();
            int start = pos;
            if (pos < n && (s.charAt(pos) == '-' || s.charAt(pos) == '+')) pos++;
            while (pos < n) {
                char c = s.charAt(pos);
                if ((c >= '0' && c <= '9') || c == '.') pos++;
                else break;
            }
            if (pos == start) return 0f;
            try {
                return Float.parseFloat(s.substring(start, pos));
            } catch (Throwable t) {
                return 0f;
            }
        }
    }

    private SvgPath() {}
}
