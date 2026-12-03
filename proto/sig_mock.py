# -*- coding: utf-8 -*-
"""按 Java 最终几何 1:1 复刻信号，并合成状态栏 mock"""
from PIL import Image, ImageDraw
import numpy as np

SS = 8
BAR_W, PITCH = 13, 21
BAR_H = [18, 23, 27, 32]
DOT, ROW_GAP = 13, 6
BARS_W = PITCH * 3 + BAR_W          # 76
BLOCK_H = BAR_H[3] + ROW_GAP + DOT  # 51
G5_GAP = 7
DIM = 84 / 255.0

ASSET = 'D:/rom/tmp/sigref/双层信号/vivo_signal_strength_0.png'
G5BOX = (86, 8, 138, 50)

def bars(levels, color=(255, 255, 255)):
    """levels: [top] 或 [top, bottom]"""
    dual = len(levels) > 1
    img = Image.new('RGBA', (BARS_W * SS, BLOCK_H * SS), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    top_off = 0 if dual else (BLOCK_H - BAR_H[3]) / 2
    base = (top_off + BAR_H[3]) * SS
    r = BAR_W * SS / 2
    for i, h in enumerate(BAR_H):
        a = 255 if i < levels[0] else int(255 * DIM)
        x = i * PITCH * SS
        d.rounded_rectangle([x, base - h * SS, x + BAR_W * SS, base], radius=r, fill=color + (a,))
    if dual:
        y0 = (top_off + BAR_H[3] + ROW_GAP) * SS
        rr = DOT * SS / 2
        for i in range(4):
            a = 255 if i < levels[1] else int(255 * DIM)
            x = i * PITCH * SS
            d.rounded_rectangle([x, y0, x + DOT * SS, y0 + DOT * SS], radius=rr, fill=color + (a,))
    return img.resize((BARS_W, BLOCK_H), Image.LANCZOS)

def g5(color=(255, 255, 255), scale=1.0):
    im = Image.open(ASSET).convert('RGBA').crop(G5BOX)
    a = np.array(im).copy()
    a[:, :, 0], a[:, :, 1], a[:, :, 2] = color
    im = Image.fromarray(a)
    if scale != 1.0:
        im = im.resize((max(1, round(im.width * scale)), max(1, round(im.height * scale))), Image.LANCZOS)
    return im

def signal(levels, color=(255, 255, 255), with5g=True):
    b = bars(levels, color)
    if not with5g:
        return b
    t = g5(color)
    W = BARS_W + G5_GAP + t.width
    H = max(BLOCK_H, t.height)
    out = Image.new('RGBA', (W, H), (0, 0, 0, 0))
    out.alpha_composite(b, (0, (H - b.height) // 2))
    out.alpha_composite(t, (BARS_W + G5_GAP, (H - t.height) // 2))
    return out

if __name__ == '__main__':
    bg = [(12, 12, 16), (247, 247, 249)]
    cases = [[4, 4], [3, 2], [1, 0], [4]]
    S = 6
    cellw, cellh = 160, 70
    sheet = Image.new('RGB', (cellw * S * 2 + 30, cellh * S * 2 + 30), (30, 30, 36))
    for ci, c in enumerate([(255, 255, 255), (0, 0, 0)]):
        for ri, lv in enumerate(cases):
            img = signal(lv, c)
            big = img.resize((img.width * S, img.height * S), Image.NEAREST)
            x = 10 + ci * (cellw * S + 10)
            y = 10 + ri * cellh * S
            d = ImageDraw.Draw(sheet)
            d.rectangle([x - 4, y - 4, x + big.width + 4, y + big.height + 4], fill=bg[ci])
            sheet.paste(big, (x, y), big)
    sheet.save('sig_final_cases.png')
    print(sheet.size)
