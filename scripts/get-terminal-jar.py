#!/usr/bin/env python3
"""Fetches Termux's terminal-emulator library and saves it without its JNI class.

NET SSH never starts local shells, so app/src/main/java/com/termux/terminal/JNI.java replaces that class and the app
needs no native code. Run this once before the first build:

    python3 scripts/get-terminal-jar.py                 # downloads the library from JitPack
    python3 scripts/get-terminal-jar.py library.aar     # uses a copy you already have
"""
import hashlib, io, pathlib, sys, urllib.request, zipfile

VERSION = "v0.118.1"
URL = f"https://jitpack.io/com/github/termux/termux-app/terminal-emulator/{VERSION}/terminal-emulator-{VERSION}.aar"
SHA256 = "d14d497cc270d557d0217362ed2a56957585d8f002bcaa0d4e94567d37ba792c"   # over the names and contents of the classes
OUT = pathlib.Path(__file__).resolve().parent.parent / "app/libs/terminal-emulator-nojni.jar"

aar = pathlib.Path(sys.argv[1]).read_bytes() if len(sys.argv) > 1 else urllib.request.urlopen(URL, timeout=60).read()
jar = zipfile.ZipFile(io.BytesIO(zipfile.ZipFile(io.BytesIO(aar)).read("classes.jar")))
classes = {n: jar.read(n) for n in sorted(jar.namelist()) if n.endswith(".class") and n != "com/termux/terminal/JNI.class"}

digest = hashlib.sha256()
for name, data in classes.items():
    digest.update(name.encode() + b"\0" + hashlib.sha256(data).digest())
if digest.hexdigest() != SHA256:
    sys.exit("The library isn't the expected version, so nothing was saved.")

OUT.parent.mkdir(parents=True, exist_ok=True)
with zipfile.ZipFile(OUT, "w", zipfile.ZIP_DEFLATED) as z:
    for name, data in classes.items():
        z.writestr(zipfile.ZipInfo(name), data)
print(f"Saved {OUT}")
