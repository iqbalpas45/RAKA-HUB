#!/usr/bin/env python3
"""Siapkan proyek Raka PTT sebelum build.

1. Salin mesin suara PTT dari aplikasi utama (PttService.kt, ImaAdpcm.kt, teks ptt.xml, ikon mic)
   ke ptt-app/ dengan nama paket com.rakahub.ptt, jadi perbaikan di satu tempat ikut ke dua aplikasi.
2. Gambar logo Raka PTT bergaya neon tropis (senja, kelapa, walkie-talkie neon) jadi ikon peluncur semua ukuran + docs/ptt-logo.png.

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


# ---------- Logo neon tropis ----------

from PIL import ImageFilter

def lerp(a, b, t): return tuple(round(a[i] + (b[i] - a[i]) * t) for i in range(3))

def grad(size, stops):
    img = Image.new("RGB", (1, size))
    for y in range(size):
        t = y / (size - 1)
        for i in range(len(stops) - 1):
            t0, c0 = stops[i]; t1, c1 = stops[i + 1]
            if t0 <= t <= t1:
                img.putpixel((0, y), lerp(c0, c1, (t - t0) / (t1 - t0 or 1))); break
    return img.resize((size, size))

def palm(d, S, x, y, h, lean, color):
    # batang melengkung
    pts = []
    for i in range(21):
        t = i / 20
        pts.append(((x + lean * t * t) * S, (y - h * t) * S))
    for i in range(len(pts) - 1):
        w = (2.6 - 1.4 * i / 20) * S
        d.line([pts[i], pts[i + 1]], fill=color, width=max(1, int(w)))
    tx, ty = pts[-1][0] / S, pts[-1][1] / S
    # daun: busur melengkung ke bawah
    for ang, ln in ((-160, 15), (-125, 13), (-60, 13), (-20, 15), (200, 11), (-95, 9)):
        a = math.radians(ang)
        leaf = []
        for i in range(13):
            t = i / 12
            lx = tx + math.cos(a) * ln * t
            ly = ty + math.sin(a) * ln * t + 6 * t * t
            leaf.append((lx, ly))
        for i in range(len(leaf) - 1):
            w = (2.4 * (1 - i / 12) + .5) * S
            d.line([(leaf[i][0] * S, leaf[i][1] * S), (leaf[i + 1][0] * S, leaf[i + 1][1] * S)], fill=color, width=max(1, int(w)))

SKY = [(0, (24, 8, 52)), (.38, (92, 20, 110)), (.6, (230, 60, 120)), (.7, (255, 140, 70)), (.7001, (40, 10, 70)), (1, (18, 6, 40))]


def background(size=1024):
    """Langit senja + matahari bergaris + laut + pohon kelapa. Grid 100x100."""
    S = size / 100
    img = grad(size, SKY).convert("RGBA")
    d = ImageDraw.Draw(img)
    # matahari setengah, di atas cakrawala (y=70)
    sun = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    sd = ImageDraw.Draw(sun)
    cx, cy, r = 50 * S, 70 * S, 30 * S
    for yy in range(int(cy - r), int(cy)):
        t = (yy - (cy - r)) / r
        c = lerp((255, 214, 63), (255, 61, 139), t)
        half = math.sqrt(max(0, r * r - (cy - yy) ** 2))
        sd.line([(cx - half, yy), (cx + half, yy)], fill=c + (255,))
    # garis-garis retro di bagian bawah matahari
    for k, gy in enumerate((54, 59, 63.5, 67)):
        sd.rectangle((0, gy * S, size, (gy + 1 + k * .55) * S), fill=(0, 0, 0, 0))
    glow = sun.filter(ImageFilter.GaussianBlur(5 * S))
    img = Image.alpha_composite(img, glow)
    img = Image.alpha_composite(img, sun)
    d = ImageDraw.Draw(img)
    # pantulan di laut
    for k, gy in enumerate((73, 77, 82, 88)):
        w = (22 - k * 4) * S
        d.line([(cx - w, gy * S), (cx + w, gy * S)], fill=(255, 110, 150, 150 - k * 25), width=int(1.3 * S))
    # pohon kelapa (siluet) kiri & kanan
    palm(d, S, 14, 100, 46, 6, (14, 4, 30, 255))
    palm(d, S, 88, 100, 38, -5, (14, 4, 30, 255))
    return img

def background_adaptive(size):
    """Latar ikon adaptif: adegan dikecilkan ke area yang tampil (72/108), langit & laut diteruskan ke tepi."""
    k = 72 / 108
    m = (1 - k) / 2
    stops = [(0, SKY[0][1])] + [(m + k * t, c) for t, c in SKY] + [(1, SKY[-1][1])]
    canvas = grad(size, stops).convert("RGBA")
    inner = background(round(size * k))
    off = (size - inner.width) // 2
    canvas.alpha_composite(inner, (off, off))
    return canvas


def radio(size=1024, glow=True):
    """Walkie-talkie garis neon (cyan) + gelombang (pink, kuning). Grid 100x100, transparan."""
    S = size / 100
    lay = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(lay)
    cyan, pink, yellow = (62, 240, 232, 255), (255, 61, 139, 255), (255, 210, 63, 255)
    W = 3.6 * S
    # badan
    d.rounded_rectangle((33 * S, 34 * S, 61 * S, 84 * S), radius=7 * S, fill=(20, 6, 40, 235), outline=cyan, width=int(W))
    # antena
    d.line([(40 * S, 34 * S), (40 * S, 15 * S)], fill=cyan, width=int(W))
    d.ellipse((37.6 * S, 11.6 * S, 42.4 * S, 16.4 * S), fill=cyan)
    # layar
    d.rounded_rectangle((38.5 * S, 41 * S, 55.5 * S, 52 * S), radius=2.5 * S, outline=pink, width=int(2.6 * S))
    # speaker
    for y in (61, 67, 73):
        d.line([(39.5 * S, y * S), (54.5 * S, y * S)], fill=yellow, width=int(2.8 * S))
    # tombol PTT samping
    d.rounded_rectangle((28 * S, 47 * S, 31.5 * S, 63 * S), radius=1.6 * S, fill=pink)
    # gelombang
    for r, c in ((10, pink), (17, yellow), (24, cyan)):
        d.arc(((62 - r) * S, (30 - r) * S, (62 + r) * S, (30 + r) * S), -80, 10, fill=c, width=int(3.2 * S))
    if not glow:
        return lay
    g = lay.filter(ImageFilter.GaussianBlur(3.2 * S))
    out = Image.alpha_composite(Image.new("RGBA", lay.size, (0, 0, 0, 0)), g)
    out = Image.alpha_composite(out, g)
    return Image.alpha_composite(out, lay)

def full_logo(size=1024):
    bg = background(size)
    fg = radio(size).resize((round(size * .86),) * 2, Image.LANCZOS)
    off = (size - fg.width) // 2
    bg.alpha_composite(fg, (off, off + round(size * .02)))
    return bg


def save_icons():
    res = os.path.join(DST, "res")
    sizes = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    big = full_logo(1024)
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
        inner = radio(1024).resize((round(fg_px * 0.66),) * 2, Image.LANCZOS)
        off = (fg_px - inner.width) // 2
        fg.alpha_composite(inner, (off, off))
        fg.save(os.path.join(folder, "ic_launcher_foreground.png"))
        background_adaptive(1024).resize((fg_px, fg_px), Image.LANCZOS).save(os.path.join(folder, "ic_launcher_background.png"))
    any_dpi = os.path.join(res, "mipmap-anydpi-v26")
    os.makedirs(any_dpi, exist_ok=True)
    adaptive = ('<?xml version="1.0" encoding="utf-8"?>\n'
                '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
                '    <background android:drawable="@mipmap/ic_launcher_background" />\n'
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
        full_logo(1024).save(sys.argv[-1])
    else:
        copy_engine()
        save_icons()
