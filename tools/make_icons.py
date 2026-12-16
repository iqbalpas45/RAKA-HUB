#!/usr/bin/env python3
"""Membuat ikon launcher Raka Hub dari gambar logo (branding/logo.png atau .jpg).

Pemakaian: python3 tools/make_icons.py branding/logo.png

Hasil:
- res/mipmap-*/ic_launcher.png          ikon biasa (seluruh logo)
- res/mipmap-*/ic_launcher_round.png    ikon bulat (lingkaran wajah)
- res/mipmap-*/ic_launcher_foreground.png + mipmap-anydpi-v26/*.xml  ikon adaptif (Android 8+)
- res/values/ic_launcher_bg.xml         warna latar ikon adaptif (diambil dari logo)
- AndroidManifest.xml memakai @mipmap/ic_launcher dan @mipmap/ic_launcher_round
- docs/logo.png                         logo untuk landing page
"""
import pathlib
import re
import sys

from PIL import Image, ImageDraw

RES = pathlib.Path("app/src/main/res")
MANIFEST = pathlib.Path("app/src/main/AndroidManifest.xml")
DENSITIES = {"mdpi": 1.0, "hdpi": 1.5, "xhdpi": 2.0, "xxhdpi": 3.0, "xxxhdpi": 4.0}

# Posisi lingkaran wajah pada logo (relatif terhadap lebar/tinggi gambar)
CIRCLE_CX, CIRCLE_CY, CIRCLE_R = 0.503, 0.437, 0.372


def square(im: Image.Image) -> Image.Image:
    w, h = im.size
    s = min(w, h)
    return im.crop(((w - s) // 2, (h - s) // 2, (w - s) // 2 + s, (h - s) // 2 + s))


def circle_mask(size: int) -> Image.Image:
    big = Image.new("L", (size * 4, size * 4), 0)
    ImageDraw.Draw(big).ellipse((0, 0, size * 4 - 1, size * 4 - 1), fill=255)
    return big.resize((size, size), Image.LANCZOS)


def main():
    logo = square(Image.open(sys.argv[1]).convert("RGB"))
    s = logo.size[0]
    bg = logo.getpixel((int(s * 0.06), int(s * 0.5)))  # warna biru tepi kiri
    hexbg = "#%02X%02X%02X" % bg

    r = int(s * CIRCLE_R)
    cx, cy = int(s * CIRCLE_CX), int(s * CIRCLE_CY)
    face = logo.crop((cx - r, cy - r, cx + r, cy + r))

    for name, k in DENSITIES.items():
        d = RES / f"mipmap-{name}"
        d.mkdir(parents=True, exist_ok=True)
        n = int(48 * k)
        logo.resize((n, n), Image.LANCZOS).save(d / "ic_launcher.png", optimize=True)

        rnd = Image.new("RGBA", (n, n), (0, 0, 0, 0))
        rnd.paste(Image.new("RGB", (n, n), bg), (0, 0), circle_mask(n))
        inner = int(n * 0.92)
        rnd.paste(face.resize((inner, inner), Image.LANCZOS), ((n - inner) // 2,) * 2, circle_mask(inner))
        rnd.save(d / "ic_launcher_round.png", optimize=True)

        f = int(108 * k)
        fg = Image.new("RGBA", (f, f), (0, 0, 0, 0))
        inner = int(f * 66 / 108)  # zona aman ikon adaptif
        fg.paste(face.resize((inner, inner), Image.LANCZOS), ((f - inner) // 2,) * 2, circle_mask(inner))
        fg.save(d / "ic_launcher_foreground.png", optimize=True)

    any26 = RES / "mipmap-anydpi-v26"
    any26.mkdir(parents=True, exist_ok=True)
    adaptive = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        '    <background android:drawable="@color/ic_launcher_bg" />\n'
        '    <foreground android:drawable="@mipmap/ic_launcher_foreground" />\n'
        '</adaptive-icon>\n'
    )
    (any26 / "ic_launcher.xml").write_text(adaptive, encoding="utf-8")
    (any26 / "ic_launcher_round.xml").write_text(adaptive, encoding="utf-8")
    (RES / "values" / "ic_launcher_bg.xml").write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n'
        f'    <color name="ic_launcher_bg">{hexbg}</color>\n</resources>\n',
        encoding="utf-8",
    )

    m = MANIFEST.read_text(encoding="utf-8")
    m = m.replace('android:icon="@drawable/ic_launcher"', 'android:icon="@mipmap/ic_launcher"')
    if "android:roundIcon" not in m:
        m = m.replace(
            'android:icon="@mipmap/ic_launcher"',
            'android:icon="@mipmap/ic_launcher"\n        android:roundIcon="@mipmap/ic_launcher_round"',
            1,
        )
    MANIFEST.write_text(m, encoding="utf-8")

    pathlib.Path("docs").mkdir(exist_ok=True)
    logo.resize((256, 256), Image.LANCZOS).save("docs/logo.png", optimize=True)
    print(f"Ikon dibuat dari {sys.argv[1]} (latar {hexbg}).")


if __name__ == "__main__":
    main()
