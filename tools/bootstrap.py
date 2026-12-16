#!/usr/bin/env python3
"""Menyusun ulang proyek Android dari dokumen serah terima EyeGuardMini (Markdown),
lalu menerapkan perubahan Raka Hub.

Pemakaian: python3 tools/bootstrap.py HANDOFF.md

- Setiap bagian "### `path`" yang diikuti blok kode ``` ditulis ke path tersebut.
- File yang SUDAH ADA di repo tidak ditimpa (mis. AndroidManifest.xml dan modul PTT
  yang sudah disesuaikan).
- Hanya file proyek Android yang diambil (app/, gradle root, .gitignore).
"""
import pathlib
import re
import sys

KEEP_ROOT = {"build.gradle.kts", "settings.gradle.kts", "gradle.properties", ".gitignore"}
HEAD = re.compile(r"^#{2,4} `([^`]+)`\s*$")
FENCE_OPEN = re.compile(r"^```[\w.+-]*\s*$")

UPDATE_URL = "https://iqbalpas45.github.io/RAKA-HUB/version.json"
APP_NAME = "Raka Hub"


def extract(md_text: str) -> dict:
    files, path, buf, inside = {}, None, [], False
    for line in md_text.splitlines():
        if inside:
            if line.rstrip() == "```":
                files[path] = "\n".join(buf) + "\n"
                inside, path, buf = False, None, []
            else:
                buf.append(line)
            continue
        m = HEAD.match(line)
        if m:
            path = m.group(1).strip()
            continue
        if path and FENCE_OPEN.match(line):
            inside, buf = True, []
            continue
        if line.strip() and path and not line.startswith("```"):
            # teks biasa di antara judul dan blok kode: abaikan, judul tetap berlaku
            pass
    return files


def wanted(p: str) -> bool:
    return p.startswith("app/") or p in KEEP_ROOT


def sub_once(path: pathlib.Path, pattern: str, repl, label: str, flags=re.S):
    if not path.exists():
        print(f"  ! {label}: {path} tidak ada")
        return False
    text = path.read_text(encoding="utf-8")
    new, n = re.subn(pattern, repl, text, count=1, flags=flags)
    if n == 0:
        print(f"  ! {label}: pola tidak ditemukan di {path}")
        return False
    path.write_text(new, encoding="utf-8")
    print(f"  ✓ {label}")
    return True


def patch(root: pathlib.Path) -> list:
    pkg = root / "app/src/main/java/com/example/eyeguardmini"
    res = root / "app/src/main/res"
    failed = []

    # 1) Nama aplikasi jadi Raka Hub
    if not sub_once(res / "values/strings.xml",
                    r'(<string name="app_name">)[^<]*(</string>)',
                    rf"\g<1>{APP_NAME}\g<2>", "nama aplikasi"):
        failed.append("app_name")

    # 2) Pemeriksa pembaruan membaca version.json di GitHub Pages
    if not sub_once(pkg / "EyeGuardPrefs.kt",
                    r'(const val UPDATE_URL\s*=\s*)"[^"]*"',
                    rf'\g<1>"{UPDATE_URL}"', "alamat pembaruan"):
        failed.append("UPDATE_URL")

    # 3) Tombol PTT di header layar utama
    button = '''

          <com.google.android.material.button.MaterialButton
              android:id="@+id/btnPtt"
              android:layout_width="wrap_content"
              android:layout_height="44dp"
              android:minWidth="0dp"
              android:paddingStart="14dp"
              android:paddingEnd="14dp"
              android:text="@string/ptt_open"
              android:textAllCaps="false"
              android:textColor="@color/on_mint"
              app:backgroundTint="@color/mint"
              app:icon="@drawable/ic_mic"
              app:iconPadding="6dp"
              app:iconSize="18dp"
              app:iconTint="@color/on_mint" />'''
    if not sub_once(res / "layout/activity_main.xml",
                    r'(android:text="@string/header_subtitle"[^>]*/>\s*</LinearLayout>)',
                    lambda m: m.group(1) + button, "tombol PTT di header"):
        failed.append("btnPtt-layout")

    # 4) Klik tombol PTT membuka layar PTT
    listener = '''
    findViewById<View>(R.id.btnPtt).setOnClickListener {
        startActivity(Intent(this, com.example.eyeguardmini.ptt.PttActivity::class.java))
    }'''
    if not sub_once(pkg / "MainActivity.kt",
                    r'(findViewById<View>\(R\.id\.tileTools\)\.setOnClickListener\s*\{\s*openSettings\(R\.id\.sectionTools\)\s*\})',
                    lambda m: m.group(1) + listener, "klik tombol PTT"):
        failed.append("btnPtt-listener")
    return failed


def main():
    md = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")
    root = pathlib.Path(".")
    files = extract(md)
    print(f"Ditemukan {len(files)} berkas di dokumen.")
    written = skipped = 0
    for p, content in files.items():
        if not wanted(p):
            continue
        dest = root / p
        if dest.exists():
            skipped += 1
            print(f"  = tetap (sudah ada): {p}")
            continue
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text(content, encoding="utf-8")
        written += 1
    print(f"Ditulis {written} berkas, {skipped} dibiarkan.")
    must = [
        "app/src/main/java/com/example/eyeguardmini/MainActivity.kt",
        "app/src/main/java/com/example/eyeguardmini/DistanceCheckService.kt",
        "app/src/main/res/layout/activity_main.xml",
        "app/src/main/res/values/strings.xml",
        "settings.gradle.kts",
    ]
    missing = [m for m in must if not (root / m).exists()]
    if missing:
        sys.exit(f"Berkas penting tidak ditemukan: {missing}")
    failed = patch(root)
    if failed:
        sys.exit(f"Patch gagal: {failed}")


if __name__ == "__main__":
    main()
