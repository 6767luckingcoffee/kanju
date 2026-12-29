#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""看剧 · 电脑版构建脚本

四步：javac -> jlink 裁 JRE -> PyInstaller 打包 -> zip

用法：
    python build_pc.py
    python build_pc.py --jdk "D:\\Apps\\jdk-17" --out D:\\build\\dist

依赖（只在构建机上要）：
    JDK 17（javac + jlink）
    Python 3.10+ 且装了 PySide6、PyInstaller
"""
import argparse
import os
import shutil
import subprocess
import sys
import time
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
WORK = os.path.join(HERE, "build_tmp")      # javac/jlink 的临时产物
DIST = os.path.join(HERE, "dist")           # PyInstaller 产物
APP_NAME = "看剧"
JRE_MODULES = "java.base,java.logging,java.security.sasl,java.naming,java.xml,jdk.crypto.ec"


def die(msg, code=1):
    print("[X] " + msg)
    sys.exit(code)


def run(cmd, **kw):
    print("    " + (cmd if isinstance(cmd, str) else " ".join(map(str, cmd))))
    p = subprocess.run(cmd, **kw)
    if p.returncode != 0:
        die("命令失败（退出码 %d）：%s" % (p.returncode, cmd), 1)


def find_jdk(arg):
    for c in (arg, os.environ.get("JDK"), r"D:\Apps\_apkbuild\jdk-17.0.13+11",
              r"C:\Program Files\Java\jdk-17", r"C:\Android\jdk-17"):
        if c and os.path.exists(os.path.join(c, "bin", "javac.exe")):
            return c
    return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jdk", default=None, help="JDK 根目录（含 bin/javac.exe 和 bin/jlink.exe）")
    ap.add_argument("--out", default=None, help="ZIP 输出目录，默认放本目录")
    ap.add_argument("--name", default="kanju-pc-1.0.0-win64", help="ZIP 名（不含 .zip）")
    a = ap.parse_args()

    jdk = find_jdk(a.jdk)
    if not jdk:
        die("找不到 JDK（要有 javac 和 jlink）。用 --jdk 指定，或设环境变量 JDK。")
    javac = os.path.join(jdk, "bin", "javac.exe")
    jlink = os.path.join(jdk, "bin", "jlink.exe")

    java_src = os.path.join(HERE, "java")
    classes = os.path.join(WORK, "out_kx_pc")
    jre = os.path.join(WORK, "jre")

    for p, what in ((java_src, "java/"), (os.path.join(HERE, "assets"), "assets/"),
                    (os.path.join(HERE, "lib", "json.jar"), "lib/json.jar"),
                    (os.path.join(HERE, "kanju_pc.py"), "kanju_pc.py")):
        if not os.path.exists(p):
            die("%s 不存在：%s" % (what, p))

    if os.path.isdir(WORK):
        shutil.rmtree(WORK)
    os.makedirs(classes)

    # [1/4] javac
    print("[1/4] javac    (.java -> .class)")
    srcs = []
    for root, _, files in os.walk(java_src):
        for f in files:
            if f.endswith(".java"):
                srcs.append(os.path.join(root, f))
    srcs.sort()
    if not srcs:
        die("没找到 .java")
    lst = os.path.join(WORK, "srcs.txt")
    with open(lst, "w", encoding="utf-8") as f:
        f.write("\n".join(p.replace("\\", "/") for p in srcs))
    run([javac, "-encoding", "UTF-8", "-nowarn",
         "-cp", os.path.join(HERE, "lib", "json.jar"),
         "-d", classes, "@" + lst])

    # [2/4] jlink 裁 JRE
    print("[2/4] jlink    (裁出约 30MB 的精简运行时)")
    run([jlink, "--add-modules", JRE_MODULES,
         "--strip-debug", "--no-header-files", "--no-man-pages",
         "--compress=2", "--output", jre])

    # [3/4] PyInstaller
    print("[3/4] PyInstaller (窗口程序，资源全部收进包内)")
    if os.path.isdir(DIST):
        shutil.rmtree(DIST)
    cmd = [sys.executable, "-m", "PyInstaller", "--noconfirm", "--clean", "--windowed",
           "--name", APP_NAME,
           "--icon", os.path.join(HERE, "kanju.ico"),
           "--paths", HERE,
           "--distpath", DIST,
           "--workpath", os.path.join(WORK, "pyi"),
           "--specpath", WORK,
           "--paths", os.path.join(HERE, "pylib"),
           "--hidden-import", "clr",
           "--hidden-import", "pythonnet",
           "--hidden-import", "clr_loader",
           "--hidden-import", "cffi",
           "--add-data", os.path.join(HERE, "assets") + os.pathsep + "assets",
           "--add-data", os.path.join(HERE, "lib") + os.pathsep + "lib",
           "--add-data", os.path.join(HERE, "pylib") + os.pathsep + "pylib",
           "--add-data", os.path.join(HERE, "pc.css") + os.pathsep + ".",
           "--add-data", os.path.join(HERE, "pc.js") + os.pathsep + ".",
           "--add-data", os.path.join(HERE, "kanju.ico") + os.pathsep + ".",
           "--add-data", classes + os.pathsep + "out_kx_pc",
           "--add-data", jre + os.pathsep + "jre",
           os.path.join(HERE, "kanju_pc.py")]
    run(cmd, cwd=WORK)

    appdir = os.path.join(DIST, APP_NAME)
    exe = os.path.join(appdir, APP_NAME + ".exe")
    if not os.path.exists(exe):
        die("打包后没看到 " + exe)

    # [4/4] zip（顶层一个同名文件夹，解压就一个成品目录）
    print("[4/4] zip      (顶层是「看剧」文件夹)")
    outdir = a.out or HERE
    os.makedirs(outdir, exist_ok=True)
    zpath = os.path.join(outdir, a.name + ".zip")
    if os.path.exists(zpath):
        os.remove(zpath)
    total = 0
    with zipfile.ZipFile(zpath, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as z:
        for dp, dn, fn in os.walk(appdir):
            for f in fn:
                full = os.path.join(dp, f)
                rel = os.path.relpath(full, DIST)
                z.write(full, rel)
                total += os.path.getsize(full)

    print("")
    print("BUILD_OK")
    print("%s  %.1f MB（原始 %.1f MB）" % (os.path.basename(zpath),
                                       os.path.getsize(zpath) / 1048576, total / 1048576))
    print("解压后双击：%s\\%s.exe" % (APP_NAME, APP_NAME))
    return 0


if __name__ == "__main__":
    sys.exit(main())
