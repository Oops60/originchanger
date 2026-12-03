# -*- coding: utf-8 -*-
"""方案对比：A=现状整图直贴  B=上排条带贴两次（间隔4）  C=同B换间隔6"""
from PIL import Image
import numpy as np

SRC = 'D:/rom/tmp/sigref/双层信号/vivo_signal_strength_{}.png'
ROW = (0, 8, 66, 34)      # 上排条带 66x26
G5  = (86, 8, 138, 50)    # 5G 文本 52x42

def load(level): return Image.open(SRC.format(level)).convert('RGBA')

def tint(im, color):
    a = np.array(im); out = a.copy()
    out[:, :, 0], out[:, :, 1], out[:, :, 2] = color
    return Image.fromarray(out)

def cur(levels, color):
    top = tint(load(levels[0]), color); bot = tint(load(levels[-1]), color)
    c = Image.new('RGBA', (148, 58), (0, 0, 0, 0))
    c.alpha_composite(top.crop((0, 0, 148, 35)), (0, 0))
    if len(levels) > 1: c.alpha_composite(bot.crop((0, 35, 148, 58)), (0, 35))
    return c

def stacked(levels, color, gap):
    rows = [tint(load(l), color).crop(ROW) for l in levels]
    W = ROW[2]; H = ROW[3] - ROW[1]
    total_h = H * len(rows) + gap * (len(rows) - 1)
    g5 = tint(load(0), color).crop(G5)
    full_h = max(total_h, g5.height)
    out = Image.new('RGBA', (W + 7 + g5.width, full_h), (0, 0, 0, 0))
    y = (full_h - total_h) // 2
    for r in rows:
        out.alpha_composite(r, (0, y)); y += H + gap
    out.alpha_composite(g5, (W + 7, (full_h - g5.height) // 2))
    return out

def sheet(out_path, bg_color, color):
    items = []
    for levels in ([4, 4], [3, 2], [1, 0], [4]):
        items.append((cur(levels, color), stacked(levels, color, 4), stacked(levels, color, 3)))
    cw = max(v.width for t in items for v in t) + 20
    ch = max(v.height for t in items for v in t) + 20
    s = 5
    sh = Image.new('RGB', (cw * 3 * s, ch * len(items) * s), bg_color)
    for row, t in enumerate(items):
        for col, v in enumerate(t):
            big = v.resize((v.width * s, v.height * s), Image.NEAREST)
            sh.paste(big, (col * cw * s + 10 * s, row * ch * s + 10 * s), big)
    sh.save(out_path)
    print(out_path, sh.size)

sheet('D:/rom/lspbuild2/proto/sig_v2_dark.png', (12, 12, 16), (255, 255, 255))
sheet('D:/rom/lspbuild2/proto/sig_v2_light.png', (244, 244, 246), (0, 0, 0))
