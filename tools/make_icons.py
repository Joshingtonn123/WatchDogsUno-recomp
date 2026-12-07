#!/usr/bin/env python3
"""Make the Android launcher icons from one picture.

Usage:  python3 tools/make_icons.py [picture] [--res DIR]

With no picture given it looks, in this order, for
    watchdogs-icon.png / .jpg / .jpeg / .webp   in the repository root
    1000962769.jpg                              in the repository root
    any picture inside the icon/ folder
If it finds none it says so and leaves the current icon alone (exit 0), so a build
without the picture still succeeds.

What it writes under android/app/src/main/res (overwriting what is there):
    drawable-nodpi/ic_wd_foreground.png         adaptive-icon foreground (432x432)
    mipmap-anydpi-v26/ic_launcher.xml           adaptive icon: black background + the picture
    mipmap-anydpi-v26/ic_launcher_round.xml     same
    mipmap-*dpi/ic_launcher.png                 square-ish icon for every density
    mipmap-*dpi/ic_launcher_round.png           round icon for every density

A portrait picture (a poster, a box cover) is cropped to a square that leans toward
its upper part, where the subject and the title usually are.
Needs Pillow (apt: python3-pil, pip: pillow).
"""
import argparse
import glob
import os
import sys

from PIL import Image, ImageDraw

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_RES = os.path.join(ROOT, "android", "app", "src", "main", "res")

LEGACY = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
FOREGROUND = 432          # 108 dp at xxxhdpi: the adaptive icon's whole canvas
VISIBLE = 288             # 72 dp: the part every launcher shows, whatever mask it uses
RESAMPLE = Image.Resampling.LANCZOS

ADAPTIVE_XML = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@android:color/black" />
    <foreground android:drawable="@drawable/ic_wd_foreground" />
</adaptive-icon>
"""


def find_source(given):
    if given:
        return given
    for ext in ("png", "jpg", "jpeg", "webp"):
        path = os.path.join(ROOT, "watchdogs-icon." + ext)
        if os.path.isfile(path):
            return path
    path = os.path.join(ROOT, "1000962769.jpg")
    if os.path.isfile(path):
        return path
    for ext in ("png", "jpg", "jpeg", "webp"):
        found = sorted(glob.glob(os.path.join(ROOT, "icon", "*." + ext)))
        if found:
            return found[0]
    return None


def square(im):
    w, h = im.size
    if w == h:
        return im
    if h > w:   # portrait: lean the crop toward the top
        top = int((h - w) * 0.25)
        return im.crop((0, top, w, top + w))
    left = (w - h) // 2
    return im.crop((left, 0, left + h, h))


def feather(size, margin):
    """Alpha that ramps from 0 at the edge to 255 `margin` pixels in, so the picture's
    border melts into the black background instead of ending on a hard line."""
    mask = Image.new("L", (size, size), 255)
    px = mask.load()
    for y in range(size):
        for x in range(size):
            d = min(x, y, size - 1 - x, size - 1 - y)
            if d < margin:
                px[x, y] = int(255 * d / margin)
    return mask


def shape_mask(size, round_icon):
    big = size * 4
    mask = Image.new("L", (big, big), 0)
    draw = ImageDraw.Draw(mask)
    if round_icon:
        draw.ellipse((0, 0, big - 1, big - 1), fill=255)
    else:
        draw.rounded_rectangle((0, 0, big - 1, big - 1), radius=int(big * 0.18), fill=255)
    return mask.resize((size, size), RESAMPLE)


def legacy_icon(art, size, round_icon):
    icon = art.resize((size, size), RESAMPLE).convert("RGBA")
    icon.putalpha(shape_mask(size, round_icon))
    return icon


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("picture", nargs="?")
    ap.add_argument("--res", default=DEFAULT_RES)
    args = ap.parse_args()

    src = find_source(args.picture)
    if not src:
        print("make_icons: no icon picture found (looked for watchdogs-icon.png/.jpg in the repo "
              "root and for the icon/ folder); keeping the existing icon")
        return 0
    print("make_icons: using", src)

    art = square(Image.open(src).convert("RGB"))

    # Adaptive foreground: the picture sits inside the 72 dp window, fading into the
    # black background around it.
    foreground = Image.new("RGBA", (FOREGROUND, FOREGROUND), (0, 0, 0, 0))
    inner = art.resize((VISIBLE, VISIBLE), RESAMPLE).convert("RGBA")
    inner.putalpha(feather(VISIBLE, 14))
    offset = (FOREGROUND - VISIBLE) // 2
    foreground.paste(inner, (offset, offset), inner)

    os.makedirs(os.path.join(args.res, "drawable-nodpi"), exist_ok=True)
    foreground.save(os.path.join(args.res, "drawable-nodpi", "ic_wd_foreground.png"), optimize=True)

    os.makedirs(os.path.join(args.res, "mipmap-anydpi-v26"), exist_ok=True)
    for name in ("ic_launcher.xml", "ic_launcher_round.xml"):
        with open(os.path.join(args.res, "mipmap-anydpi-v26", name), "w", encoding="utf-8") as f:
            f.write(ADAPTIVE_XML)

    for density, size in LEGACY.items():
        folder = os.path.join(args.res, "mipmap-" + density)
        os.makedirs(folder, exist_ok=True)
        legacy_icon(art, size, False).save(os.path.join(folder, "ic_launcher.png"), optimize=True)
        legacy_icon(art, size, True).save(os.path.join(folder, "ic_launcher_round.png"), optimize=True)

    print("make_icons: wrote the adaptive icon and %d legacy sizes under %s" % (len(LEGACY) * 2, args.res))
    return 0


if __name__ == "__main__":
    sys.exit(main())
