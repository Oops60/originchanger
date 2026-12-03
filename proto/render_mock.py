# -*- coding: utf-8 -*-
"""离线复刻模块绘制逻辑，产出 1:1 状态栏效果图（深/浅两版）"""
from PIL import Image
import numpy as np

SIG = 'D:/rom/tmp/sigref/双层信号/vivo_signal_strength_{}.png'
BAT = {0: 'D:/rom/iqoo15/battery_big/stat_sys_battery_digital.png',
       1: 'D:/rom/iqoo15/battery_big/stat_sys_battery_digital_darkmode.png',
       2: 'D:/rom/iqoo15/battery_big/stat_sys_battery_charge_digit.png',
       3: 'D:/rom/iqoo15/battery_big/stat_sys_battery_charge_digit_darkmode.png'}

ROW = (0, 8, 66, 34)
G5 = (86, 8, 138, 50)
ROW_H, ROW_GAP, BLOCK_W, G5_H = 26, 4, 138, 42

def block_h(rows): return max(G5_H, ROW_H * rows + ROW_GAP * (rows - 1))

def tint(im, color):
    a = np.array(im).copy()
    a[:, :, 0], a[:, :, 1], a[:, :, 2] = color
    return Image.fromarray(a)

def signal(levels, color):
    """复刻 drawFromAsset：整块 138 x blockH，条带按各自等级贴"""
    rows = len(levels)
    bh = block_h(rows)
    out = Image.new('RGBA', (BLOCK_W, bh), (0, 0, 0, 0))
    th = ROW_H * rows + ROW_GAP * (rows - 1)
    y = (bh - th) // 2
    for lv in levels:
        strip = tint(Image.open(SIG.format(lv)).convert('RGBA').crop(ROW), color)
        out.alpha_composite(strip, (ROW[0], y))
        y += ROW_H + ROW_GAP
    g5 = tint(Image.open(SIG.format(0)).convert('RGBA').crop(G5), color)
    out.alpha_composite(g5, (G5[0], (bh - G5_H) // 2))
    return out

def battery(level, dark, charging=False):
    # dark=True 表示深色状态栏 -> 用白色字形（无后缀那张）
    idx = (2 if charging else 0) + (0 if dark else 1)
    im = Image.open(BAT[idx]).convert('RGBA')
    fh = im.height // 100
    return im.crop((0, (level - 1) * fh, im.width, level * fh))

def bar(width, height, dark, levels, bat_level, bb_pct=None):
    bg = (8, 8, 10, 255) if dark else (247, 247, 248, 255)
    img = Image.new('RGBA', (width, height), bg)
    color = (255, 255, 255) if dark else (0, 0, 0)
    # 状态栏内容整体垂直中心（实测 96.5，条带从 y=57 起）
    cy = height // 2
    sig = signal(levels, color)
    sx = 1030
    img.alpha_composite(sig, (sx, cy - sig.height // 2))
    bat = battery(bat_level, dark)
    bx = 1236 + (124 - bat.width) // 2     # view 124 宽内居中
    img.alpha_composite(bat, (bx, cy - bat.height // 2))
    return img

cases = [(1440, 80, True, [4, 3], 80), (1440, 80, False, [4, 3], 80),
         (1440, 80, True, [2, 1], 25), (1440, 80, False, [3, 4], 25),
         (1440, 80, True, [4], 100)]
tiles = [bar(*c) for c in cases]
pad = 10
W = max(t.width for t in tiles) + pad * 2
H = sum(t.height + pad for t in tiles) + pad
sheet = Image.new('RGB', (W, H), (40, 40, 46))
y = pad
for t in tiles:
    sheet.paste(t, (pad, y), t); y += t.height + pad
sheet.save('D:/rom/lspbuild2/proto/mock_full.png')
sheet = sheet.crop((980, 0, 1440, sheet.height))
sheet.save('D:/rom/lspbuild2/proto/mock_1x.png')
sheet.resize((sheet.width * 3, sheet.height * 3), Image.NEAREST).save('D:/rom/lspbuild2/proto/mock_3x.png')
print('ok', sheet.size)
