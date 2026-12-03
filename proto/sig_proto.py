# -*- coding: utf-8 -*-
"""信号绘制原型：对比 素材直贴 vs 自绘 iOS 双排阶梯条"""
from PIL import Image, ImageDraw
import numpy as np

SRC = 'D:/rom/tmp/sigref/双层信号/vivo_signal_strength_{}.png'
ASSET_W, ASSET_H = 148, 58
BARS_X0, PITCH, BAR_W = 6, 16, 11
TOP_HEIGHTS = [13, 17, 21, 26]     # 素材实测：上排四根
G5 = (86, 8, 138, 50)              # 5G 文本区域

def asset(level):
    return Image.open(SRC.format(level)).convert('RGBA')

def tint(im, color, alpha_scale=1.0):
    a = np.array(im)
    r, g, b = color
    out = a.copy()
    out[:, :, 0] = r
    out[:, :, 1] = g
    out[:, :, 2] = b
    out[:, :, 3] = (a[:, :, 3].astype(np.float32) * alpha_scale).astype(np.uint8)
    return Image.fromarray(out)

def g5_img(color):
    im = asset(0).crop(G5)
    return tint(im, color)

def draw_variant_asset(levels, color):
    """现状：整张素材两排直贴"""
    top = tint(asset(levels[0]), color)
    bot = tint(asset(levels[1] if len(levels) > 1 else levels[0]), color)
    canvas = Image.new('RGBA', (ASSET_W, ASSET_H), (0, 0, 0, 0))
    canvas.alpha_composite(top.crop((0, 0, ASSET_W, 35)), (0, 0))
    if len(levels) > 1:
        canvas.alpha_composite(bot.crop((0, 35, ASSET_W, ASSET_H)), (0, 35))
    return canvas, 60

def draw_rows(levels, color, height_scale=0.62, gap=4, dim=70):
    """自绘：每排 4 根阶梯条，未点亮的暗色"""
    heights = [max(3, round(h * height_scale)) for h in TOP_HEIGHTS]
    row_h = heights[-1]
    rows = len(levels)
    block_h = row_h * rows + gap * (rows - 1)
    width = BARS_X0 + PITCH * 3 + BAR_W
    canvas = Image.new('RGBA', (width, block_h + 2), (0, 0, 0, 0))
    d = ImageDraw.Draw(canvas)
    for r, lv in enumerate(levels):
        base_y = 1 + r * (row_h + gap) + row_h     # 底边
        for i in range(4):
            h = heights[i]
            x0 = BARS_X0 + i * PITCH
            y0 = base_y - h
            on = i < lv
            a = 255 if on else dim
            d.rounded_rectangle([x0, y0, x0 + BAR_W - 1, base_y - 1],
                                radius=BAR_W / 2, fill=(color[0], color[1], color[2], a))
    return canvas, block_h

def compose(bars_img, bars_w, color, pad_gap=7):
    g5 = g5_img(color)
    W = bars_w + pad_gap + g5.width
    H = max(bars_img.height, g5.height)
    out = Image.new('RGBA', (W, H), (0, 0, 0, 0))
    out.alpha_composite(bars_img, (0, (H - bars_img.height) // 2))
    out.alpha_composite(g5, (bars_w + pad_gap, (H - g5.height) // 2))
    return out

def showcase():
    variants = []
    for levels in ([4, 3], [2, 1]):
        a, aw = draw_variant_asset(levels, (255, 255, 255))
        b, bw = draw_rows(levels, (255, 255, 255), 0.62, 4)
        c, cw = draw_rows(levels, (255, 255, 255), 0.50, 3)
        variants.append((levels,
                         compose(a, aw, (255, 255, 255)),
                         compose(b, bw, (255, 255, 255)),
                         compose(c, cw, (255, 255, 255))))
    cell_w = max(v.width for _, a, b, c in variants for v in (a, b, c)) + 24
    cell_h = max(v.height for _, a, b, c in variants for v in (a, b, c)) + 24
    scale = 5
    sheet = Image.new('RGB', (cell_w * 3 * scale, cell_h * len(variants) * scale), (18, 18, 22))
    for row, (levels, a, b, c) in enumerate(variants):
        for col, v in enumerate((a, b, c)):
            big = v.resize((v.width * scale, v.height * scale), Image.NEAREST)
            sheet.paste(big, (col * cell_w * scale + 12 * scale, row * cell_h * scale + 12 * scale), big)
    sheet.save('D:/rom/lspbuild2/proto/sig_variants.png')
    print('size', sheet.size)

showcase()
