"""Draws the ROOMie logo: a screen with a ring of LEDs around it, one colour per side (flat, no gradients).

    python make_logo.py          # writes roomie_logo.png (256 px) and roomie.ico next to this file
"""
from __future__ import annotations

import math
from pathlib import Path

from PIL import Image, ImageDraw

HERE = Path(__file__).resolve().parent
TILE = "#1b1e27"
SCREEN = "#0d0e12"
GLARE = "#222632"
SIDES = {"top": "#ff9b85", "right": "#ffc533", "bottom": "#59d499", "left": "#57c1ff"}


def draw(size: int = 1024) -> Image.Image:
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    s = size
    d.rounded_rectangle((0, 0, s - 1, s - 1), radius=int(s * 0.23), fill=TILE)

    # the screen
    x0, y0, x1, y1 = s * 0.27, s * 0.32, s * 0.73, s * 0.68
    d.rounded_rectangle((x0, y0, x1, y1), radius=s * 0.035, fill=SCREEN)
    d.rounded_rectangle((x0 + s * 0.035, y0 + s * 0.035, x0 + s * 0.20, y0 + s * 0.075), radius=s * 0.02, fill=GLARE)

    # the LEDs: a ring around the screen, each side its own colour
    gap = s * 0.075
    lx0, ly0, lx1, ly1 = x0 - gap, y0 - gap, x1 + gap, y1 + gap
    r = s * 0.024
    n_h, n_v = 9, 6
    pts = []
    for i in range(n_h):                                        # top, left to right
        pts.append((lx0 + (lx1 - lx0) * i / (n_h - 1), ly0, "top"))
    for i in range(1, n_v):                                     # right, top to bottom
        pts.append((lx1, ly0 + (ly1 - ly0) * i / (n_v - 1), "right"))
    for i in range(1, n_h):                                     # bottom, right to left
        pts.append((lx1 - (lx1 - lx0) * i / (n_h - 1), ly1, "bottom"))
    for i in range(1, n_v - 1):                                 # left, bottom to top
        pts.append((lx0, ly1 - (ly1 - ly0) * i / (n_v - 1), "left"))
    for x, y, side in pts:
        d.ellipse((x - r, y - r, x + r, y + r), fill=SIDES[side])
    return img


def main():
    big = draw(1024)
    png = big.resize((256, 256), Image.LANCZOS)
    png.save(HERE / "roomie_logo.png")
    big.save(HERE / "roomie.ico", sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
    print("wrote", HERE / "roomie_logo.png", HERE / "roomie.ico")


if __name__ == "__main__":
    main()

