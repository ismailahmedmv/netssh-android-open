#!/usr/bin/env python3
"""Checks the Store package's manifest, script and images without Windows. Needs Pillow.

    python3 desktop/msix/check_manifest.py

MakeAppx checks the manifest against Microsoft's full schema when the package is built. This finds
the common mistakes earlier. It prints every problem and then exits with 1.
"""
import os
import re
import sys
import xml.etree.ElementTree as ET

from PIL import Image

from make_images import ASSETS, HERE, ICO, ICO_SIZES, IMAGES, image_sizes

DESKTOP = os.path.dirname(HERE)
NS = {
    "f": "http://schemas.microsoft.com/appx/manifest/foundation/windows10",
    "uap": "http://schemas.microsoft.com/appx/manifest/uap/windows10",
    "rescap": "http://schemas.microsoft.com/appx/manifest/foundation/windows10/restrictedcapabilities",
}
SAMPLE = {
    "IDENTITY_NAME": "Sample.NETSSH",
    "PUBLISHER": "CN=00000000-0000-0000-0000-000000000000",
    "PUBLISHER_DISPLAY_NAME": "Sample",
    "VERSION": "1.0.0.0",
}
problems: list[str] = []


def check(ok: object, message: str) -> None:
    if not ok:
        problems.append(message)


def read(*path: str) -> str:
    with open(os.path.join(DESKTOP, *path), encoding="utf-8") as f:
        return f.read()


def tag(el: ET.Element) -> str:
    uri, local = el.tag[1:].split("}")
    prefix = next((p for p, u in NS.items() if u == uri), uri)
    return local if prefix == "f" else f"{prefix}:{local}"


def check_manifest() -> None:
    text = read("msix", "AppxManifest.xml")
    body = re.sub(r"<!--.*?-->", "", text, flags=re.S)
    used = set(re.findall(r"\{\{([A-Z_]+)\}\}", body))
    check(used == set(SAMPLE), f"placeholders are {sorted(used)}, expected {sorted(SAMPLE)}")
    for key, value in SAMPLE.items():
        text = text.replace("{{" + key + "}}", value)
    try:
        root = ET.fromstring(text.encode())
    except ET.ParseError as e:
        problems.append(f"AppxManifest.xml is not well-formed: {e}")
        return

    order = ["Identity", "Properties", "Dependencies", "Resources", "Applications", "Capabilities"]
    check([tag(c) for c in root] == order, f"<Package> must hold {order}, in this order")
    check(root.get("IgnorableNamespaces") == "uap rescap", "IgnorableNamespaces must be 'uap rescap'")
    identity = root.find("f:Identity", NS)
    check(identity is not None and identity.get("ProcessorArchitecture") == "x64", "the package must be x64")
    family = root.find("f:Dependencies/f:TargetDeviceFamily", NS)
    check(family is not None and (family.get("Name"), family.get("MinVersion")) == ("Windows.Desktop", "10.0.17763.0"),
          "TargetDeviceFamily must be Windows.Desktop from 10.0.17763.0 (Windows 10 1809)")

    # The program is named after Gradle's packageName, and the script looks for the same file.
    gradle = re.search(r'packageName\s*=\s*"([^"]+)"', read("app", "build.gradle.kts"))
    exe = f"{gradle.group(1)}.exe" if gradle else None
    apps = root.findall("f:Applications/f:Application", NS)
    check(len(apps) == 1, "expected one <Application>")
    for app in apps:
        check(app.get("Executable") == exe, f"Executable must be {exe} (packageName in app/build.gradle.kts)")
        check(app.get("EntryPoint") == "Windows.FullTrustApplication", "EntryPoint must be Windows.FullTrustApplication")
        check([tag(c) for c in app] == ["uap:VisualElements"], "the app must have no extensions (startup task, links)")
    check(f'$Exe = "{exe}"' in read("msix", "build-msix.ps1"), f"build-msix.ps1's $Exe must be {exe}")
    check(re.search(r"(?m)^appVersion=[1-9]\d*\.\d+\.\d+\s*$", read("gradle.properties")), "gradle.properties needs appVersion=x.y.z")

    names = [el.text for el in root.findall("f:Properties/f:DisplayName", NS)]
    names += [el.get("DisplayName") for el in root.iter(f"{{{NS['uap']}}}VisualElements")]
    check(len(names) == 2 and len(set(names)) == 1, f"the two DisplayNames differ: {names}")
    caps = [(tag(c), c.get("Name")) for c in root.findall("f:Capabilities/*", NS)]
    check(caps == [("Capability", "internetClient"), ("rescap:Capability", "runFullTrust")], f"unexpected capabilities: {caps}")

    refs = {v for el in root.iter() for v in [*el.attrib.values(), (el.text or "").strip()] if v.endswith(".png")}
    check(refs == {f"Assets\\{name}.png" for name in IMAGES}, f"the manifest's images are {sorted(refs)}, make_images.py makes {sorted(IMAGES)}")


def check_images() -> None:
    expected = image_sizes()
    there = set(os.listdir(ASSETS)) if os.path.isdir(ASSETS) else set()
    check(there == set(expected), f"Assets/ is not what make_images.py makes: {sorted(there ^ set(expected))}")
    for name in sorted(there & set(expected)):
        path = os.path.join(ASSETS, name)
        with Image.open(path) as im:
            check((im.format, im.size) == ("PNG", expected[name]), f"{name} is {im.format} {im.size}, expected PNG {expected[name]}")
        check(os.path.getsize(path) <= 200 * 1024, f"{name} is over 200 KB, the limit for package images")
    with Image.open(ICO) as im:
        check(im.info["sizes"] == {(s, s) for s in ICO_SIZES}, "icon.ico doesn't have the expected sizes")


if __name__ == "__main__":
    check_manifest()
    check_images()
    for p in problems:
        print("problem:", p)
    if problems:
        sys.exit(1)
    print("Manifest, script and images are in order.")
