#!/usr/bin/env python3
"""Makes the Windows images from the app icon, icon-1024.png (a copy of the iOS app's icon).
Run it again when the icon changes. Needs Pillow.

    python3 desktop/msix/make_images.py

It writes, beside this file:
- icon.ico: the icon of "NET SSH.exe", 16 to 256 px;
- Assets/: the package's images (named in AppxManifest.xml). Every image is made at each scale
  Windows uses, and the app icon (Square44x44Logo) also at exact pixel sizes ("targetsize"),
  for the taskbar, Start and Alt+Tab. MakePri indexes them and Windows picks the best one.

Up to 48 px the icon is cropped to the glass tile in its middle: the whole icon would leave the
">_" only a few pixels.
"""
import os
import shutil

from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
MASTER = os.path.join(HERE, "icon-1024.png")
ASSETS = os.path.join(HERE, "Assets")
ICO = os.path.join(HERE, "icon.ico")

SCALES = (100, 125, 150, 200, 400)
# Name: size at scale 100, and the icon's side as a share of the height.
IMAGES = {
    "Square44x44Logo": ((44, 44), 0.92),
    "Square150x150Logo": ((150, 150), 0.6),
    "Wide310x150Logo": ((310, 150), 0.6),
    "StoreLogo": ((50, 50), 0.92),
}
TARGET_SIZES = (16, 20, 24, 30, 32, 36, 40, 48, 60, 64, 72, 80, 96, 256)
# Plain, and without a plate behind it on a dark and on a light taskbar.
TARGET_FORMS = ("", "_altform-unplated", "_altform-lightunplated")
ICO_SIZES = (16, 20, 24, 32, 40, 48, 64, 256)

RADIUS = 0.225                 # corner radius, as a share of the side
TILE = (190, 190, 834, 834)    # the glass tile inside the master
SMALL = 48


def image_sizes() -> dict[str, tuple[int, int]]:
    """Every file in Assets/ and its size in pixels (check_manifest.py uses this too)."""
    sizes = {f"{name}.scale-{s}.png": (round(w * s / 100), round(h * s / 100))
             for name, ((w, h), _) in IMAGES.items() for s in SCALES}
    sizes |= {f"Square44x44Logo.targetsize-{t}{form}.png": (t, t) for t in TARGET_SIZES for form in TARGET_FORMS}
    return sizes


def icon(side: int) -> Image.Image:
    """The icon as a rounded square on transparent."""
    art = Image.open(MASTER).convert("RGB")
    if side <= SMALL:
        art = art.crop(TILE)
    big = art.width
    mask = Image.new("L", art.size, 0)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, big - 1, big - 1), radius=round(big * RADIUS), fill=255)
    art.putalpha(mask)
    return art.resize((side, side), Image.LANCZOS)


def centred(size: tuple[int, int], side: int) -> Image.Image:
    canvas = Image.new("RGBA", size, (0, 0, 0, 0))
    canvas.paste(icon(side), ((size[0] - side) // 2, (size[1] - side) // 2))
    return canvas


def main() -> None:
    shutil.rmtree(ASSETS, ignore_errors=True)
    os.makedirs(ASSETS)
    for file, size in image_sizes().items():
        name = file.split(".")[0]
        share = 1 if "targetsize" in file else IMAGES[name][1]
        centred(size, round(size[1] * share)).save(os.path.join(ASSETS, file), optimize=True)
    icons = [icon(s) for s in ICO_SIZES]
    icons[-1].save(ICO, sizes=[(s, s) for s in ICO_SIZES], append_images=icons[:-1])
    print(f"wrote {len(image_sizes())} images to Assets/ and icon.ico")


if __name__ == "__main__":
    main()
