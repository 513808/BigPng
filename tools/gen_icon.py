#!/usr/bin/env python3
"""Generate the BigPng launcher icon (C/D1 layout, Material 3 palette)."""
import os
from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
S = 512
FONT_B = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"


def vertical_gradient(c1, c2):
    im = Image.new("RGB", (S, S))
    px = im.load()
    for y in range(S):
        t = y / (S - 1)
        col = tuple(int(c1[i] + (c2[i] - c1[i]) * t) for i in range(3))
        for x in range(S):
            px[x, y] = col
    return im


# light rounded card
img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
img.paste(vertical_gradient((254, 247, 255), (234, 221, 255)), (0, 0))
mask = Image.new("L", (S, S), 0)
ImageDraw.Draw(mask).rounded_rectangle((0, 0, S - 1, S - 1), radius=112, fill=255)
img.putalpha(mask)
d = ImageDraw.Draw(img)
d.rounded_rectangle((4, 4, S - 5, S - 5), radius=107,
                    outline=(255, 251, 254, 255), width=5)


def ink(text, font):
    b = d.textbbox((0, 0), text, font=font)
    return b, b[2] - b[0], b[3] - b[1]


fb = ImageFont.truetype(FONT_B, 104)
fp = ImageFont.truetype(FONT_B, 136)
bb, bw, bh = ink("Big", fb)
pb, pw, ph = ink("Png", fp)
gap, bar_h, bar_gap, bar_w = 12, 12, 26, 88
total = bh + gap + ph + bar_gap + bar_h
y = (S - total) / 2
d.text(((S - bw) / 2 - bb[0], y - bb[1]), "Big", font=fb, fill=(29, 27, 32, 255))
y2 = y + bh + gap
d.text(((S - pw) / 2 - pb[0], y2 - pb[1]), "Png", font=fp, fill=(103, 80, 164, 255))

yb = y2 + ph + bar_gap
d.rounded_rectangle((S / 2 - bar_w / 2, yb, S / 2 + bar_w / 2, yb + bar_h),
                    radius=6, fill=(103, 80, 164, 255))

for dpi, size in [("mdpi", 48), ("hdpi", 72), ("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)]:
    out = os.path.join(ROOT, "res", "mipmap-" + dpi, "ic_launcher.png")
    os.makedirs(os.path.dirname(out), exist_ok=True)
    img.resize((size, size), Image.LANCZOS).save(out)
print("icons written")
