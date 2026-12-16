#!/usr/bin/env python3
"""Siapkan proyek Raka PTT sebelum build.

1. Salin mesin suara PTT dari aplikasi utama (PttService.kt, ImaAdpcm.kt, teks ptt.xml, ikon mic)
   ke ptt-app/ dengan nama paket com.rakahub.ptt, jadi perbaikan di satu tempat ikut ke dua aplikasi.
2. Gambar logo Raka PTT bergaya coretan (doodle) jadi ikon peluncur semua ukuran + docs/ptt-logo.png.

Jalankan dari akar repo:  python3 tools/make_ptt_app.py
"""
import math
import os
import random
import re
import shutil
import sys

from PIL import Image, ImageDraw

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "app", "src", "main")
DST = os.path.join(ROOT, "ptt-app", "app", "src", "main")
OLD_PKG = os.path.join(SRC, "java", "com", "example", "eyeguardmini", "ptt")
NEW_PKG = os.path.join(DST, "java", "com", "rakahub", "ptt")


def copy_engine():
    os.makedirs(NEW_PKG, exist_ok=True)
    for name in ("PttService.kt", "ImaAdpcm.kt"):
        # Raka PTT punya PttService sendiri (bisa dua room sekaligus); jangan ditimpa
        if name == "PttService.kt" and os.path.exists(os.path.join(NEW_PKG, name)):
            continue
        with open(os.path.join(OLD_PKG, name), encoding="utf-8") as f:
            s = f.read()
        s = s.replace("package com.example.eyeguardmini.ptt", "package com.rakahub.ptt")
        s = s.replace("import com.example.eyeguardmini.R\n", "")
        s = s.replace("com.example.eyeguardmini.ptt.", "com.rakahub.ptt.")
        s = s.replace("PttActivity::class.java", "MainActivity::class.java")
        s = s.replace('"EyeGuardMini:ptt"', '"RakaPTT:ptt"')
        s = s.replace("Terpisah dari DistanceCheckService, jadi perlindungan mata tetap berjalan sendiri.", "")
        if "eyeguardmini" in s.lower():
            sys.exit(f"{name}: masih ada rujukan ke aplikasi lama")
        with open(os.path.join(NEW_PKG, name), "w", encoding="utf-8") as f:
            f.write(s)
    os.makedirs(os.path.join(DST, "res", "values"), exist_ok=True)
    os.makedirs(os.path.join(DST, "res", "drawable"), exist_ok=True)
    with open(os.path.join(SRC, "res", "values", "ptt.xml"), encoding="utf-8") as f:
        xml = f.read()
    xml = xml.replace(">PTT Keluarga<", ">Raka PTT<")
    with open(os.path.join(DST, "res", "values", "ptt.xml"), "w", encoding="utf-8") as f:
        f.write(xml)
    shutil.copy(os.path.join(SRC, "res", "drawable", "ic_mic.xml"), os.path.join(DST, "res", "drawable", "ic_mic.xml"))
    print("mesin PTT disalin")


# ---------- Logo coretan ----------

PAL = {"orange": (255, 159, 28), "green": (46, 204, 113), "pink": (255, 95, 162), "blue": (30, 167, 255),
       "purple": (177, 92, 255), "yellow": (255, 214, 10), "red": (255, 69, 58), "white": (240, 240, 240)}


def wobble(pts, rng, amt, step=2.2):
    """Pecah garis jadi titik-titik kecil lalu goyangkan, seperti digambar tangan."""
    out = []
    for i, (x, y) in enumerate(pts):
        if i:
            ax, ay = pts[i - 1]
            n = max(1, round(math.hypot(x - ax, y - ay) / step))
            for t in range(1, n):
                out.append((ax + (x - ax) * t / n + rng.uniform(-amt, amt) * .7,
                            ay + (y - ay) * t / n + rng.uniform(-amt, amt) * .7))
        out.append((x + rng.uniform(-amt, amt), y + rng.uniform(-amt, amt)))
    return out


def line(d, pts, color, w, S):
    pts = [((x - 6) * S, (y + 5) * S) for x, y in pts]  # geser agar gambar di tengah
    d.line(pts, fill=color, width=int(w * S), joint="curve")
    r = w * S / 2
    for x, y in (pts[0], pts[-1]):
        d.ellipse((x - r, y - r, x + r, y + r), fill=color)


def wobbly_rect(x0, y0, x1, y1, rad, rng, amt):
    pts = []
    corners = [(x1 - rad, y0 + rad, -90), (x1 - rad, y1 - rad, 0), (x0 + rad, y1 - rad, 90), (x0 + rad, y0 + rad, 180)]
    for cx, cy, a0 in corners:
        for t in range(5):
            a = math.radians(a0 + t * 22.5)
            pts.append((cx + math.cos(a) * rad, cy + math.sin(a) * rad))
    pts.append(pts[0])
    pts.append((pts[1][0] + 2, pts[1][1] + 1))  # ujung garis sedikit kebablasan
    return wobble(pts, rng, amt, 4)


def arc(cx, cy, r, a0, a1, rng, amt):
    pts = [(cx + math.cos(math.radians(a)) * r, cy + math.sin(math.radians(a)) * r)
           for a in [a0 + (a1 - a0) * t / 10 for t in range(11)]]
    return wobble(pts, rng, amt, 3)


def draw_logo(size=1024, bg=(0, 0, 0), full_bleed=True):
    """Walkie-talkie coretan warna-warni + gelombang sinyal, di atas hitam. Grid 100x100."""
    S = size / 100
    img = Image.new("RGBA", (size, size), bg + (255,) if full_bleed else (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    rng = random.Random(7)
    A = 1.1
    # badan radio (oranye), digambar dua kali sedikit bergeser biar terasa coretan
    line(d, wobbly_rect(30, 34, 62, 84, 7, rng, A), PAL["orange"], 3.2, S)
    line(d, wobbly_rect(31, 35, 61, 83, 7, rng, A * 1.4), PAL["orange"], 1.4, S)
    # antena (kuning) + ujung bulat
    line(d, wobble([(37, 34), (36.5, 14)], rng, A), PAL["yellow"], 3.2, S)
    line(d, wobble([(34.5, 13), (38.5, 13.5), (36.5, 10), (34.5, 13)], rng, .6, 1.5), PAL["yellow"], 2.6, S)
    # layar kecil (biru)
    line(d, wobbly_rect(36, 41, 56, 52, 2.5, rng, .8), PAL["blue"], 2.6, S)
    # speaker: garis-garis pendek (hijau)
    for i, y in enumerate((60, 66, 72)):
        line(d, wobble([(37 + rng.uniform(-1, 1), y), (55 + rng.uniform(-1, 1), y + rng.uniform(-1.4, 1.4))], rng, A),
             PAL["green"], 2.8, S)
    # tombol bicara di samping (merah muda)
    line(d, wobble([(28.5, 48), (24.5, 49), (24, 62), (28.5, 63)], rng, .8), PAL["pink"], 3, S)
    # gelombang sinyal (ungu, biru, merah) di kanan atas
    for r, c in ((11, "purple"), (19, "blue"), (27, "red")):
        line(d, arc(62, 30, r, -75, 15, rng, A), PAL[c], 3.2, S)
    return img


def save_icons():
    res = os.path.join(DST, "res")
    sizes = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    big = draw_logo(1024)
    # ikon persegi dengan sudut membulat, dan versi bulat
    for dens, px in sizes.items():
        folder = os.path.join(res, f"mipmap-{dens}")
        os.makedirs(folder, exist_ok=True)
        sq = big.resize((px, px), Image.LANCZOS)
        mask = Image.new("L", (px * 4, px * 4), 0)
        ImageDraw.Draw(mask).rounded_rectangle((0, 0, px * 4 - 1, px * 4 - 1), radius=px * 4 * 0.22, fill=255)
        sq.putalpha(mask.resize((px, px), Image.LANCZOS))
        sq.save(os.path.join(folder, "ic_launcher.png"))
        rd = big.resize((px, px), Image.LANCZOS)
        mask = Image.new("L", (px * 4, px * 4), 0)
        ImageDraw.Draw(mask).ellipse((0, 0, px * 4 - 1, px * 4 - 1), fill=255)
        rd.putalpha(mask.resize((px, px), Image.LANCZOS))
        rd.save(os.path.join(folder, "ic_launcher_round.png"))
        # lapisan depan ikon adaptif: logo diperkecil ke area aman (66%) di kanvas 108dp
        fg_px = round(px * 108 / 48)
        fg = Image.new("RGBA", (fg_px, fg_px), (0, 0, 0, 0))
        inner = draw_logo(1024, full_bleed=False).resize((round(fg_px * 0.72),) * 2, Image.LANCZOS)
        off = (fg_px - inner.width) // 2
        fg.paste(inner, (off, off), inner)
        fg.save(os.path.join(folder, "ic_launcher_foreground.png"))
    any_dpi = os.path.join(res, "mipmap-anydpi-v26")
    os.makedirs(any_dpi, exist_ok=True)
    adaptive = ('<?xml version="1.0" encoding="utf-8"?>\n'
                '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
                '    <background android:drawable="@color/ic_launcher_bg" />\n'
                '    <foreground android:drawable="@mipmap/ic_launcher_foreground" />\n'
                '</adaptive-icon>\n')
    for n in ("ic_launcher.xml", "ic_launcher_round.xml"):
        with open(os.path.join(any_dpi, n), "w") as f:
            f.write(adaptive)
    with open(os.path.join(res, "values", "ic_launcher_bg.xml"), "w") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="ic_launcher_bg">#000000</color>\n</resources>\n')
    docs = os.path.join(ROOT, "docs")
    os.makedirs(docs, exist_ok=True)
    big.resize((512, 512), Image.LANCZOS).save(os.path.join(docs, "ptt-logo.png"))
    print("logo dibuat")


if __name__ == "__main__":
    if "--logo-only" in sys.argv:
        draw_logo(1024).save(sys.argv[-1])
    else:
        copy_engine()
        save_icons()
