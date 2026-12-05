#!/usr/bin/env python3
"""Builds the launcher icon from the Code - OSS logo that lives in the VS Code repository
(resources/server/code-512.png, MIT licensed). The logo becomes the foreground layer of the adaptive icon,
scaled to stay inside the area that no launcher mask cuts off.

If the logo or Pillow is missing it does nothing, and the app keeps the simple icon it ships with.

usage: make-icon.py <logo.png> <res-dir>
"""
import os
import sys


def main():
    if len(sys.argv) != 3:
        raise SystemExit(__doc__)
    src, res = sys.argv[1], sys.argv[2]
    try:
        from PIL import Image, ImageDraw
    except ImportError:
        print('Pillow is not available: keeping the built-in icon')
        return
    if not os.path.isfile(src):
        print('%s not found: keeping the built-in icon' % src)
        return

    logo = Image.open(src).convert('RGBA')
    # The file has the logo on a white card. Make the white that touches the outside transparent (the
    # white stripes inside the blue shapes are enclosed, so they stay), leaving the logo alone.
    flat = Image.new('RGB', logo.size, (255, 255, 255))
    flat.paste(logo, mask=logo.getchannel('A'))
    marker = (255, 0, 255)
    ImageDraw.floodfill(flat, (0, 0), marker, thresh=40)
    outside = Image.eval(flat.getchannel('G'), lambda g: 255 if g == 0 else 0)  # marker has G = 0
    logo.putalpha(Image.eval(outside, lambda v: 255 - v))
    box = logo.getchannel('A').getbbox()
    if not box:
        print('The logo is empty: keeping the built-in icon')
        return
    logo = logo.crop(box)

    size = 432  # 108 dp at xxxhdpi, the size of an adaptive icon layer
    w, h = logo.size
    scale = size * 0.70 / ((w * w + h * h) ** 0.5)  # the logo's diagonal fits the safe circle
    logo = logo.resize((max(1, round(w * scale)), max(1, round(h * scale))), Image.LANCZOS)
    canvas = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    canvas.paste(logo, ((size - logo.width) // 2, (size - logo.height) // 2), logo)

    out = os.path.join(res, 'drawable-nodpi')
    os.makedirs(out, exist_ok=True)
    canvas.save(os.path.join(out, 'ic_launcher_foreground.png'), optimize=True)
    # Both files would define the same resource name.
    vector = os.path.join(res, 'drawable', 'ic_launcher_foreground.xml')
    if os.path.exists(vector):
        os.remove(vector)
    print('Wrote the launcher icon from %s' % src)


main()
