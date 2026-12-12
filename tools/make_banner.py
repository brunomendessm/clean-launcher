"""Generates the Android TV banner (res/drawable-xhdpi/banner.webp, 640x360 = 320x180dp at xhdpi).

Dark background with soft blue lights (same falloff as the launcher's animated background),
dithered so the gradients don't band, and the app name on top. Saved as lossless WebP:
same pixels as PNG (lossy formats smear the dither and bring banding back), ~25% smaller.

    python tools/make_banner.py [--font path/to/bold.ttf] [--font-light path/to/regular.ttf]

Needs Pillow and numpy.
"""
import argparse
import os

import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont

W, H = 640, 360
SS = 3  # text supersampling

BASE = (4, 7, 15)
# (x, y, radius as fraction of width, colour, strength)
LIGHTS = [
    (0.04, -0.06, 0.72, (44, 104, 255), 0.80),
    (0.98, 1.10, 0.70, (18, 172, 240), 0.70),
    (0.72, -0.08, 0.42, (104, 84, 255), 0.40),
    (0.24, 1.14, 0.44, (30, 82, 225), 0.40),
]
BRIGHTNESS = 0.55
# Lower = softer, more diffuse lights.
FALLOFF = 1.9
# Edge vignette: how much the very border darkens, and how far in (fraction of height) it fades.
VIGNETTE = 0.32
VIGNETTE_SIZE = 0.22


def background():
    y, x = np.mgrid[0:H, 0:W].astype(np.float64)
    img = np.zeros((H, W, 3)) + np.array(BASE, dtype=np.float64)
    for cx, cy, r, color, k in LIGHTS:
        rr = (r * W) ** 2
        d = ((x - cx * W) ** 2 + (y - cy * H) ** 2) / rr
        f = np.clip(1.0 - d, 0.0, 1.0) ** FALLOFF * k
        img += f[..., None] * np.array(color, dtype=np.float64)
    img *= BRIGHTNESS
    # Soft vignette keeps the edges deep.
    vx = (x / W - 0.5) * 2
    vy = (y / H - 0.5) * 2
    img *= (1.0 - 0.28 * np.clip(vx ** 2 + vy ** 2, 0, 2) / 2)[..., None]
    # Edge vignette: horizontal and vertical fades multiplied, so corners darken smoothly (no diagonal seams).
    def fade(dist):
        t = np.clip(dist / (VIGNETTE_SIZE * H), 0.0, 1.0)
        t = t * t * (3 - 2 * t)
        return 1.0 - VIGNETTE * (1.0 - t)
    img *= (fade(np.minimum(x, W - 1 - x)) * fade(np.minimum(y, H - 1 - y)))[..., None]
    # Dither: add uniform noise of one 8-bit step before rounding.
    rng = np.random.default_rng(7)
    img += rng.uniform(-0.5, 0.5, img.shape)
    return Image.fromarray(np.clip(np.round(img), 0, 255).astype(np.uint8), "RGB")


def find_font(candidates):
    for c in candidates:
        if c and os.path.exists(c):
            return c
    raise SystemExit("No font found; pass --font / --font-light")


def text_layer(bold_path, light_path):
    big = Image.new("RGBA", (W * SS, H * SS), (0, 0, 0, 0))
    d = ImageDraw.Draw(big)
    size = 70 * SS
    bold = ImageFont.truetype(bold_path, size)
    light = ImageFont.truetype(light_path, size)
    a, b = "Clean", " Launcher"
    wa = d.textlength(a, font=bold)
    wb = d.textlength(b, font=light)
    asc, desc = bold.getmetrics()
    x = (W * SS - (wa + wb)) / 2
    y = (H * SS - (asc + desc)) / 2 - 4 * SS
    d.text((x, y), a, font=bold, fill=(255, 255, 255, 255))
    d.text((x + wa, y), b, font=light, fill=(255, 255, 255, 215))
    return big.resize((W, H), Image.LANCZOS)


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    out = os.path.join(here, "..", "res", "drawable-xhdpi", "banner.webp")
    p = argparse.ArgumentParser()
    p.add_argument("--font")
    p.add_argument("--font-light")
    args = p.parse_args()
    fonts = "C:/Windows/Fonts"
    bold = find_font([args.font, f"{fonts}/seguisb.ttf", f"{fonts}/segoeuib.ttf", f"{fonts}/arialbd.ttf",
                      "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"])
    light = find_font([args.font_light, f"{fonts}/segoeuil.ttf", f"{fonts}/segoeui.ttf", f"{fonts}/arial.ttf",
                       "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"])

    img = background().convert("RGBA")
    text = text_layer(bold, light)
    # Soft drop shadow under the text.
    shadow = Image.new("RGBA", text.size, (0, 0, 0, 0))
    shadow.putalpha(text.getchannel("A").point(lambda v: int(v * 0.55)))
    shadow = shadow.filter(ImageFilter.GaussianBlur(7))
    img.alpha_composite(shadow, (0, 3))
    img.alpha_composite(text)

    os.makedirs(os.path.dirname(out), exist_ok=True)
    img.convert("RGB").save(out, "WEBP", lossless=True, method=6)
    print("wrote", os.path.normpath(out), "fonts:", os.path.basename(bold), "+", os.path.basename(light))


if __name__ == "__main__":
    main()
