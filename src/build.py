#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""看剧 App 构建脚本（不用 Gradle）。

八步手搓：aapt2 compile -> aapt2 link -> javac -> jar -> d8 -> adddex -> zipalign -> apksigner

用法：
    python build.py
    python build.py --jdk D:\\Android\\jdk-17 --bt ... --jar ... --ks ... --kspass 123456 --out kanju.apk

也可以全用环境变量：JDK / BT / ANDROID_JAR / KS / KS_PASS / OUT_APK
"""
import argparse
import os
import shutil
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = HERE
OUT = os.path.join(HERE, "out")


def die(msg, code=1):
    print("[X] " + msg)
    sys.exit(code)


def run(cmd, **kw):
    print("    " + (cmd if isinstance(cmd, str) else " ".join(map(str, cmd))))
    p = subprocess.run(cmd, **kw)
    if p.returncode != 0:
        die("命令失败（退出码 %d）：%s" % (p.returncode, cmd), 1)


def need(path, what):
    if not os.path.exists(path):
        die("%s 不存在：%s" % (what, path))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jdk", default=os.environ.get("JDK", r"C:\Android\jdk-17"))
    ap.add_argument("--bt", default=os.environ.get("BT", r"C:\Android\build-tools\34.0.0"))
    ap.add_argument("--jar", dest="jar", default=os.environ.get(
        "ANDROID_JAR", r"C:\Android\platforms\android-34\android.jar"))
    ap.add_argument("--ks", default=os.environ.get("KS", os.path.join(SRC, "my.keystore")))
    ap.add_argument("--kspass", default=os.environ.get("KS_PASS", "123456"))
    ap.add_argument("--out", default=os.environ.get("OUT_APK", os.path.join(SRC, "kanju.apk")))
    ap.add_argument("--min-sdk", default="24")
    ap.add_argument("--target-sdk", default="34")
    a = ap.parse_args()

    jdk, bt, ajar = a.jdk, a.bt, a.jar
    aapt2 = os.path.join(bt, "aapt2.exe")
    zipalign = os.path.join(bt, "zipalign.exe")
    d8 = os.path.join(bt, "d8.bat")
    apksigner = os.path.join(bt, "apksigner.bat")
    javac = os.path.join(jdk, "bin", "javac.exe")
    jar = os.path.join(jdk, "bin", "jar.exe")

    for p, what in ((ajar, "android.jar"), (aapt2, "aapt2.exe"), (zipalign, "zipalign.exe"),
                    (d8, "d8.bat"), (apksigner, "apksigner.bat"), (javac, "javac.exe"),
                    (jar, "jar.exe"), (a.ks, "keystore")):
        need(p, what)

    res = os.path.join(SRC, "res")
    assets = os.path.join(SRC, "assets")
    manifest = os.path.join(SRC, "AndroidManifest.xml")
    srcdir = os.path.join(SRC, "java", "com", "dfy", "kx")
    dexer = os.path.join(SRC, "adddex.py")
    for p, what in ((res, "res/"), (assets, "assets/"), (manifest, "AndroidManifest.xml"),
                    (srcdir, "java/com/dfy/kx/"), (dexer, "adddex.py")):
        need(p, what)

    if os.path.isdir(OUT):
        shutil.rmtree(OUT)
    os.makedirs(os.path.join(OUT, "classes"))
    os.makedirs(os.path.join(OUT, "dex"))

    # [1/8]
    print("[1/8] aapt2 compile   (res -> res.zip)")
    run([aapt2, "compile", "--dir", res, "-o", os.path.join(OUT, "res.zip")])

    # [2/8]
    print("[2/8] aapt2 link      (res + manifest + assets -> unsigned.apk)")
    run([aapt2, "link",
         "-o", os.path.join(OUT, "unsigned.apk"),
         "-I", ajar,
         "--manifest", manifest,
         "-R", os.path.join(OUT, "res.zip"),
         "-A", assets,
         "--min-sdk-version", a.min_sdk,
         "--target-sdk-version", a.target_sdk,
         "--auto-add-overlay"])

    # [3/8]
    print("[3/8] javac           (.java -> .class)")
    srcs_file = os.path.join(OUT, "srcs.txt")
    java_files = []
    for root, _, files in os.walk(srcdir):
        for f in files:
            if f.endswith(".java"):
                java_files.append(os.path.join(root, f))
    java_files.sort()
    if not java_files:
        die("没找到 .java 文件")
    with open(srcs_file, "w", encoding="utf-8") as f:
        f.write("\n".join(p.replace("\\", "/") for p in java_files))
    run([javac, "-source", "8", "-target", "8", "-encoding", "UTF-8", "-nowarn",
         "-bootclasspath", ajar, "-cp", ajar,
         "-d", os.path.join(OUT, "classes"), "@" + srcs_file])

    # [4/8]
    print("[4/8] jar             (.class -> classes.jar)")
    run([jar, "cf", os.path.join(OUT, "classes.jar"), "-C", os.path.join(OUT, "classes"), "."])

    # [5/8]
    print("[5/8] d8              (classes.jar -> classes.dex)")
    run(["cmd", "/c", d8, "--lib", ajar, "--min-api", a.min_sdk, "--release",
         "--output", os.path.join(OUT, "dex"), os.path.join(OUT, "classes.jar")])

    # [6/8]
    print("[6/8] adddex          (把 classes.dex 塞进 apk)")
    run([sys.executable, dexer, os.path.join(OUT, "unsigned.apk"),
         os.path.join(OUT, "dex", "classes.dex"), os.path.join(OUT, "withdex.apk")])

    # [7/8]
    print("[7/8] zipalign        (4 字节对齐)")
    run([zipalign, "-f", "-p", "4", os.path.join(OUT, "withdex.apk"),
         os.path.join(OUT, "aligned.apk")])

    # [8/8]
    print("[8/8] apksigner       (签名 + 自校验)")
    run(["cmd", "/c", apksigner, "sign", "--ks", a.ks,
         "--ks-pass", "pass:" + a.kspass, "--key-pass", "pass:" + a.kspass,
         "--out", a.out, os.path.join(OUT, "aligned.apk")])
    run(["cmd", "/c", apksigner, "verify", a.out])

    print("")
    print("BUILD_OK")
    print("%s  %d 字节" % (os.path.basename(a.out), os.path.getsize(a.out)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
