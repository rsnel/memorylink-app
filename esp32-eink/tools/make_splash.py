#!/usr/bin/env python3
"""Make the e-ink splash images (data/splash_*.bin) from the app's splash art.

The splash is the Droste version of the MemoryLink splash (the whole splash,
fitted on a blurred copy of itself, inside its own picture frame), dithered
to the panel's colours and stored like the server's raw4 images: palette
indices (the order of PANEL_COLORS below and in config.h), two pixels per
byte, first pixel in the high nibble, row by row in the panel's own scan
order (528 wide, 792 high: portrait).

  splash_portrait.bin   PANEL_ROTATION 0
  splash_landscape.bin  PANEL_ROTATION 90 (landscape turned clockwise)

Rotations 180 and 270 are made by the firmware by reading these backwards.
Run again after changing PANEL_COLORS:  python3 tools/make_splash.py
"""
import os
import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageOps

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
ART = os.path.join(ROOT, "..", "app", "src", "main", "res", "drawable-nodpi", "splash_{}.jpg")

PANEL_W, PANEL_H = 528, 792  # scan order

# Where the portrait crop sits: 0 = keep the top, 1 = keep the bottom.
PORTRAIT_CROP_FROM_TOP = 0.24

# Keep in step with PANEL_COLORS in config.h (from the datasheet's colour
# limits, brightened so the panel's white counts as white; until measured).
PANEL_COLORS = ["#3c334c", "#dfe8e1", "#ded626", "#b13224", "#495dae", "#4a855a"]

# The picture frame's corners in the splash art (fractions), as in the app.
OPEN = {
    "landscape": [0.410920, 0.566489, 0.595905, 0.561170, 0.609914, 0.757979, 0.421695, 0.771277],
    "portrait": [0.311170, 0.492098, 0.722074, 0.491379, 0.740691, 0.775144, 0.319149, 0.777299],
}


def perspective_coeffs(dst, src):
    a, b = [], []
    for (x, y), (u, v) in zip(dst, src):
        a.append([x, y, 1, 0, 0, 0, -u * x, -u * y]); b.append(u)
        a.append([0, 0, 0, x, y, 1, -v * x, -v * y]); b.append(v)
    return tuple(np.linalg.solve(np.array(a, float), np.array(b, float)))


def blurred_cover(img, w, h):
    s = 64 / max(img.size)
    small = img.resize((max(1, int(img.width * s)), max(1, int(img.height * s))), Image.BILINEAR)
    for _ in range(2):
        small = small.filter(ImageFilter.BoxBlur(2))
    return ImageOps.fit(small, (w, h), Image.BILINEAR)


def droste(name, depth=4):
    art = Image.open(ART.format(name)).convert("RGB")
    W, H = art.size
    o = OPEN[name]
    quad = [(o[i] * W, o[i + 1] * H) for i in range(0, 8, 2)]
    ow = (np.hypot(quad[1][0] - quad[0][0], quad[1][1] - quad[0][1]) +
          np.hypot(quad[2][0] - quad[3][0], quad[2][1] - quad[3][1])) / 2
    oh = (np.hypot(quad[3][0] - quad[0][0], quad[3][1] - quad[0][1]) +
          np.hypot(quad[2][0] - quad[1][0], quad[2][1] - quad[1][1])) / 2
    cw, ch = int(ow * 1.5), int(oh * 1.5)
    img = art.copy()
    for _ in range(depth):
        content = Image.blend(blurred_cover(img, cw, ch), Image.new("RGB", (cw, ch)), 0x66 / 255)
        fitted = ImageOps.contain(img, (cw, ch), Image.LANCZOS)
        content.paste(fitted, ((cw - fitted.width) // 2, (ch - fitted.height) // 2))
        warped = content.transform((W, H), Image.PERSPECTIVE,
                                   perspective_coeffs(quad, [(0, 0), (cw, 0), (cw, ch), (0, ch)]),
                                   Image.BICUBIC)
        mask = Image.new("L", (W, H), 0)
        ImageDraw.Draw(mask).polygon(quad, fill=255)
        nxt = art.copy()
        nxt.paste(warped, (0, 0), mask)
        img = nxt
    return img


def dither(img):
    pal = []
    for c in PANEL_COLORS:
        pal += [int(c[1:3], 16), int(c[3:5], 16), int(c[5:7], 16)]
    pal += pal[:3] * (256 - len(PANEL_COLORS))
    p = Image.new("P", (1, 1))
    p.putpalette(pal)
    return img.quantize(palette=p, dither=Image.Dither.FLOYDSTEINBERG)


def pack(img):
    data = img.tobytes()
    return bytes((data[i] << 4) | data[i + 1] for i in range(0, len(data), 2))


def main():
    os.makedirs(os.path.join(ROOT, "data"), exist_ok=True)
    # The portrait art is taller than the panel: crop mostly from the bottom,
    # so the hearts at the top and the whole picture frame both stay in.
    portrait = dither(ImageOps.fit(droste("portrait"), (PANEL_W, PANEL_H), Image.LANCZOS,
                                   centering=(0.5, PORTRAIT_CROP_FROM_TOP)))
    preview_p = portrait.convert("RGB")
    # Landscape as seen, turned clockwise into the panel's scan order (as
    # the server does for rotate=90).
    landscape = dither(ImageOps.fit(droste("landscape"), (PANEL_H, PANEL_W), Image.LANCZOS))
    preview_l = landscape.convert("RGB")
    landscape = landscape.transpose(Image.Transpose.ROTATE_270)
    for name, img in (("portrait", portrait), ("landscape", landscape)):
        assert img.size == (PANEL_W, PANEL_H)
        with open(os.path.join(ROOT, "data", f"splash_{name}.bin"), "wb") as f:
            f.write(pack(img))
    preview_p.save(os.path.join(ROOT, "data", "preview_portrait.png"))
    preview_l.save(os.path.join(ROOT, "data", "preview_landscape.png"))
    print("wrote data/splash_portrait.bin, data/splash_landscape.bin and previews")


if __name__ == "__main__":
    main()
