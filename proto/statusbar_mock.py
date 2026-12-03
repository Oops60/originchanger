# -*- coding: utf-8 -*-
"""1:1 状态栏 mock：新信号几何 + 104x51 电池"""
from PIL import Image
from sig_mock import signal

BAT_W = 'D:/rom/iqoo15/battery_big/stat_sys_battery_digital.png'
BAT_D = 'D:/rom/iqoo15/battery_big/stat_sys_battery_digital_darkmode.png'

def battery(level, dark):
    im = Image.open(BAT_W if dark else BAT_D).convert('RGBA')
    fh = im.height // 100
    return im.crop((0, (level - 1) * fh, im.width, level * fh))

def bar(w, h, dark, levels, lvl):
    img = Image.new('RGBA', (w, h), (9, 9, 11, 255) if dark else (248, 248, 250, 255))
    c = (255, 255, 255) if dark else (0, 0, 0)
    s = signal(levels, c)
    img.alpha_composite(s, (1032, (h - s.height) // 2))
    b = battery(lvl, dark)
    img.alpha_composite(b, (1236 + (124 - b.width) // 2, (h - b.height) // 2))
    return img

cases = [(True, [4, 4], 80), (False, [4, 4], 80),
         (True, [3, 2], 25), (False, [2, 1], 25),
         (True, [4], 100), (False, [4], 100)]
tiles = [bar(1440, 96, *c) for c in cases]
pad = 6
sheet = Image.new('RGB', (1440, sum(t.height + pad for t in tiles) + pad), (40, 40, 46))
y = pad
for t in tiles:
    sheet.paste(t, (0, y), t); y += t.height + pad
full = sheet.copy()
full.save('statusbar_full.png')
crop = sheet.crop((990, 0, 1440, sheet.height))
crop.save('statusbar_1x.png')
crop.resize((crop.width * 3, crop.height * 3), Image.NEAREST).save('statusbar_3x.png')
print(crop.size)
