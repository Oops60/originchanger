package com.android.originchanger;

import android.graphics.Matrix;
import android.graphics.Path;

/**
 * 把 TypeGlyphs 里的字形拼成一段文字（5G / 4G / 5GA / 5G+ …）。
 *
 * 字形坐标由 fontTools 导出时已经做过 y 翻转：cap 顶 = 0，基线 = TypeGlyphs.CAP_H。
 * 所以这里只需要按 cap 高度整体缩放，再按步进宽度横向排开。
 */
final class TypeLabel {

    private static final Path[] BASE = new Path[TypeGlyphs.CHARS.length()];

    private TypeLabel() {}

    /** 文字总宽度（含右侧边距，不含行尾微调） */
    static float width(String s, float cap) {
        if (s == null || s.isEmpty()) return 0f;
        float k = cap / TypeGlyphs.CAP_H;
        float w = 0f;
        for (int i = 0; i < s.length(); i++) {
            int idx = TypeGlyphs.indexOf(s.charAt(i));
            if (idx >= 0) w += TypeGlyphs.ADV[idx] * k;
        }
        return w;
    }

    /** 生成整段文字路径，坐标原点在左上（cap 顶），高度 = cap */
    static Path build(String s, float cap) {
        Path out = new Path();
        if (s == null || s.isEmpty()) return out;

        float k = cap / TypeGlyphs.CAP_H;
        float x = 0f;
        Matrix m = new Matrix();
        for (int i = 0; i < s.length(); i++) {
            int idx = TypeGlyphs.indexOf(s.charAt(i));
            if (idx < 0) continue;
            Path base = base(idx);
            if (base != null) {
                m.setScale(k, k);
                m.postTranslate(x, 0f);
                out.addPath(base, m);
            }
            x += TypeGlyphs.ADV[idx] * k;
        }
        return out;
    }

    private static Path base(int idx) {
        if (idx < 0 || idx >= BASE.length) return null;
        Path p = BASE[idx];
        if (p != null) return p;
        p = parse(TypeGlyphs.PATHS[idx]);
        BASE[idx] = p;
        return p;
    }

    /** 极简 SVG path 解析：只处理字体轮廓会用到的 M/L/H/V/Q/C/Z（绝对坐标） */
    private static Path parse(String d) {
        Path p = new Path();
        if (d == null || d.isEmpty()) return p;

        int i = 0;
        int n = d.length();
        char cmd = 0;
        float cx = 0f, cy = 0f;
        float sx = 0f, sy = 0f;

        while (i < n) {
            char c = d.charAt(i);
            if (c == ' ') {
                i++;
                continue;
            }
            if (Character.isLetter(c)) {
                cmd = c;
                i++;
                if (cmd == 'Z' || cmd == 'z') {
                    p.close();
                    cx = sx;
                    cy = sy;
                    continue;
                }
                continue;
            }

            float[] a = new float[6];
            int cnt = readArgs(d, i, a);
            i = nextIndex;
            // 每条命令的参数个数不同：H/V 只有 1 个参数！
            // （旧版统一要求 cnt>=2，路径在第一个 H/V 处就被截断，
            //   真机上 5G 渲染成「点+椭圆」正是这个原因）
            int need;
            switch (cmd) {
                case 'H': case 'V': need = 1; break;
                case 'Q':           need = 4; break;
                case 'C':           need = 6; break;
                default:            need = 2; break;
            }
            if (cnt < need) break;

            switch (cmd) {
                case 'M':
                    cx = a[0];
                    cy = a[1];
                    sx = cx;
                    sy = cy;
                    p.moveTo(cx, cy);
                    // 后续隐式坐标按 L 处理
                    cmd = 'L';
                    break;
                case 'L':
                    cx = a[0];
                    cy = a[1];
                    p.lineTo(cx, cy);
                    break;
                case 'H':
                    cx = a[0];
                    p.lineTo(cx, cy);
                    break;
                case 'V':
                    cy = a[0];
                    p.lineTo(cx, cy);
                    break;
                case 'Q':
                    p.quadTo(a[0], a[1], a[2], a[3]);
                    cx = a[2];
                    cy = a[3];
                    break;
                case 'C':
                    p.cubicTo(a[0], a[1], a[2], a[3], a[4], a[5]);
                    cx = a[4];
                    cy = a[5];
                    break;
                default:
                    // 不认识的命令：跳过这组数字
                    break;
            }
        }
        return p;
    }

    private static int nextIndex;

    /** 从 i 开始读最多 6 个数字，返回实际数量；nextIndex 指向下一段起点 */
    private static int readArgs(String d, int i, float[] out) {
        int cnt = 0;
        int n = d.length();
        while (cnt < out.length && i < n) {
            char c = d.charAt(i);
            if (c == ' ') {
                i++;
                continue;
            }
            if (Character.isLetter(c)) break;
            int start = i;
            if (c == '-' || c == '+') i++;
            while (i < n && (Character.isDigit(d.charAt(i)) || d.charAt(i) == '.')) i++;
            if (i > start) {
                try {
                    out[cnt++] = Float.parseFloat(d.substring(start, i));
                } catch (NumberFormatException e) {
                    break;
                }
            } else {
                i++;
            }
            // 数字之间允许逗号/空格
            while (i < n && (d.charAt(i) == ' ' || d.charAt(i) == ',')) i++;
            // 如果下一个是字母，结束
            if (i < n && Character.isLetter(d.charAt(i))) break;
        }
        nextIndex = i;
        return cnt;
    }
}
