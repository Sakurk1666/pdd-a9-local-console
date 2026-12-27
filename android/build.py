#!/usr/bin/env python3
"""Build and sign the A9 Console APK with the Android SDK build-tools (no Gradle)."""
import os
import shutil
import subprocess
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
SDK = os.environ.get("ANDROID_SDK") or os.environ.get("ANDROID_HOME") or r"D:\Android\Sdk"
_BT_ROOT = os.path.join(SDK, "build-tools")
_BT_NAME = os.environ.get("ANDROID_BUILD_TOOLS") or max(os.listdir(_BT_ROOT))
BT = os.path.join(_BT_ROOT, _BT_NAME)
_PLAT_ROOT = os.path.join(SDK, "platforms")
_PLAT_NAME = os.environ.get("ANDROID_PLATFORM") or max(p for p in os.listdir(_PLAT_ROOT) if p.startswith("android-"))
PLAT = os.path.join(_PLAT_ROOT, _PLAT_NAME, "android.jar")
KS = os.environ.get("DEBUG_KEYSTORE") or os.path.join(os.path.expanduser("~"), ".android", "debug.keystore")
BUILD = os.path.join(HERE, "build")


def run(cmd, cwd=HERE):
    print(">", " ".join(str(c) for c in cmd[:4]), "...")
    p = subprocess.run(cmd, cwd=cwd)
    if p.returncode != 0:
        sys.exit(p.returncode)


def main():
    if os.path.isdir(BUILD):
        shutil.rmtree(BUILD)
    for d in ("gen", "classes", "dex"):
        os.makedirs(os.path.join(BUILD, d))
    run([os.path.join(BT, "aapt2.exe"), "compile", "--dir", "res", "-o", "build/res.zip"])
    run([os.path.join(BT, "aapt2.exe"), "link", "-o", "build/base.apk", "--manifest", "AndroidManifest.xml",
         "-I", PLAT, "--java", "build/gen", "-A", "assets", "build/res.zip", "--auto-add-overlay"])
    srcs = []
    for root in ("src", "build/gen"):
        for dp, _, fns in os.walk(os.path.join(HERE, root)):
            for fn in fns:
                if fn.endswith(".java"):
                    srcs.append(os.path.join(dp, fn))
    run(["javac", "-encoding", "UTF-8", "-source", "8", "-target", "8", "-classpath", PLAT, "-d", "build/classes"] + srcs)
    classes = []
    for dp, _, fns in os.walk(os.path.join(BUILD, "classes")):
        for fn in fns:
            if fn.endswith(".class"):
                classes.append(os.path.join(dp, fn))
    run(["java", "-cp", os.path.join(BT, "lib", "d8.jar"), "com.android.tools.r8.D8",
         "--lib", PLAT, "--min-api", "26", "--output", "build/dex"] + classes)
    with zipfile.ZipFile(os.path.join(BUILD, "base.apk"), "a", zipfile.ZIP_DEFLATED) as z:
        z.write(os.path.join(BUILD, "dex", "classes.dex"), "classes.dex")
    run([os.path.join(BT, "zipalign.exe"), "-f", "-p", "4", "build/base.apk", "build/aligned.apk"])
    run(["java", "-jar", os.path.join(BT, "lib", "apksigner.jar"), "sign",
         "--ks", KS, "--ks-pass", "pass:android", "--key-pass", "pass:android",
         "--ks-key-alias", "androiddebugkey", "--out", "build/a9-console.apk", "build/aligned.apk"])
    print("BUILT:", os.path.join(BUILD, "a9-console.apk"), os.path.getsize(os.path.join(BUILD, "a9-console.apk")), "bytes")


if __name__ == "__main__":
    main()
