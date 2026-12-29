# 怎么编译

不用 Gradle，不用 Android Studio —— 八个 android 命令行工具串一遍，**全程约 5 秒**。

```
python build.py            ← 入口（build.bat 只是包了一层）
```

---

## 一、需要装什么

| 项 | 版本 | 必须 | 说明 |
|---|---|---|---|
| **JDK** | 17 | ✅ | `javac` 用 `-source 8 -target 8`（安卓只要 Java 8 字节码） |
| **Android SDK Build-Tools** | 34.0.0 | ✅ | 只需要 5 个文件：`aapt2`、`d8.bat`、`zipalign`、`apksigner.bat`、（可选 `apksigner` 的同目录 java 库） |
| **android.jar** | API 34 | ✅ | 编译期粘用的 Android 类库：`platforms/android-34/android.jar` |
| **Python** | 3.8+ | ✅ | 跑 `build.py` 和 `adddex.py`（往 APK 里塞 dex） |

只拿得到 Build-Tools 和 android.jar 就行，不必装整个 SDK：

```
sdkmanager "build-tools;34.0.0" "platforms;android-34"
```

## 二、指定路径

三种方式，任选一种：

**1）命令行参数（最省事）**

```bat
python build.py ^
  --jdk  D:\Android\jdk-17 ^
  --bt   D:\Android\build-tools\34.0.0 ^
  --jar  D:\Android\platforms\android-34\android.jar ^
  --ks   my.keystore --kspass 你的密码 ^
  --out  kanju.apk
```

**2）环境变量**

| 变量 | 含义 | 默认值 |
|---|---|---|
| `JDK` | JDK 根目录 | `C:\Android\jdk-17` |
| `BT` | 含 `aapt2.exe` / `d8.bat` / `zipalign.exe` / `apksigner.bat` 的目录 | `C:\Android\build-tools\34.0.0` |
| `ANDROID_JAR` | 编译期 Android 类库 | `C:\Android\platforms\android-34\android.jar` |
| `KS` / `KS_PASS` | 签名 keystore 和密码 | `src\my.keystore` / `123456` |
| `OUT_APK` | 产物路径 | `src\kanju.apk` |

**3）直接改 `build.py` 顶部的 argparse 默认值**

## 三、签名密钥

自己生成一个，别用别人的：

```bat
keytool -genkeypair -v -keystore my.keystore -alias mykey ^
  -keyalg RSA -keysize 2048 -validity 10000 ^
  -storepass 你的密码 -keypass 你的密码 ^
  -dname "CN=Someone, OU=Dev, O=Home, L=City, S=State, C=CN"
```

> 覆盖安装时签名必须一致，否则系统会拒绝升级。换签名了就请先卸载旧版（数据会清）。

## 四、八步在干什么

`build.py` 里每步一条注释，就是下面这八条：

| 步 | 命令 | 干什么 | 容易翻车的地方 |
|---|---|---|---|
| 1 | `aapt2 compile --dir res -o out\res.zip` | 把 `res/` 编译成扁平资源包 | |
| 2 | `aapt2 link -o unsigned.apk -I android.jar --manifest ... -R res.zip -A assets --min-sdk-version 24 --target-sdk-version 34` | 生成「有资源没代码」的 APK | **一定要带 `-A assets`**，漏了装上白屏（见下） |
| 3 | `javac -source 8 -target 8 -encoding UTF-8 -bootclasspath android.jar -d out\classes @srcs.txt` | 21 个 `.java` → `.class` | 必须 `-source 8 -target 8` + `-bootclasspath android.jar` |
| 4 | `jar cf classes.jar -C out\classes .` | 打包给 d8 吃 | |
| 5 | `d8 --lib android.jar --min-api 24 --release --output out\dex classes.jar` | `.class` → `classes.dex` | `--lib` 不能少 |
| 6 | `python adddex.py unsigned.apk out\dex\classes.dex withdex.apk` | 把 dex 塞进 APK | **`resources.arsc` 必须 STORED（不压缩）**，脚本里已处理 |
| 7 | `zipalign -f -p 4 withdex.apk aligned.apk` | 4 字节对齐 | |
| 8 | `apksigner sign --ks ... --out kanju.apk aligned.apk` + `verify` | 签名 + 自校验 | |

跑完输出 `BUILD_OK`，然后一行 `<文件名>  <字节数>`。

## 五、踩过的坑

### 1. `aapt2 link` 不带 `-A assets` → 装上白屏

APK 能装、App 能起，但 WebView 加载不到 `index.html`，一片纯白，logcat 只有 `ERR_FILE_NOT_FOUND`。

### 2. `javac` 没 `-bootclasspath android.jar` → 真机上 `NoSuchMethodError`

能编译、能装、能启动，一调到某个方法就崩。因为 javac 跑去找了 JDK 自带的 `java.*` 实现，安卓的 libcore 里没有那些方法。

### 3. `d8` 没 `--lib android.jar` → 报「缺类」

尤其用到 `java.util.function`、`java.time` 这类，d8 得知道目标平台上有没有。

### 4. `resources.arsc` 被压缩 → targetSdk ≥ 30 直接拒装

`adddex.py` 是重新打的 zip，它已经强制 `resources.arsc` 和 `*.so` 用 `ZIP_STORED`。

### 5. 在 `.bat` 里写中文乱码 / 莫名报 `'l' is not recognized`

cmd 的代码页和 UTF-8 中文混在一起很容易出这毛病。所以**真正的逻辑全放在 `build.py` 里**，`build.bat` 只剩三行（`chcp 65001` + `python build.py %*`），里面一个中文都没有。

### 6. 改了 Java 代码必须重跑全部八步

`build.py` 本来就是全量跑（5 秒），别自己搞增量。

### 7. 只改 `assets/index.html` 时

其实也能全量跑（5 秒），省事。真要省：1→2→6→7→8 也行。

### 8. `javac` 的 `@srcs.txt` 里路径要正斜杠

javac 把反斜杠当转义符（`D:\x\a.java` 会被当成 `D:_x_a.java`）。`build.py` 已经转成 `D:/x/a.java`。

## 六、体积从哪来

```
APK           463 KB
  其中 dex     ~205 KB
  assets       ~600 KB 原始（压缩后 ~160 KB）
  res          很小
```

没有 AndroidX、没有 Kotlin 运行时、没有图片资源（只有一张 512 的启动图标）、没有多语言。全部界面就是那一个 `assets/index.html`（195 KB 未压缩）。

## 七、改界面不用碰 Java

`assets/index.html` 里是纯 HTML/CSS/JS，单文件。开头的：

```js
var C = { ... }        // 主题色
```

改完重新构建就行。

## 八、关于「零源」

本版本 `Sources.java` **不自带任何采集站**（`ALL` 是空的，`BUILTIN = 0`）；
采集站地址清单见仓库根目录 README 的「采集站清单」一节，在设置页里手动添加。
想恢复内置：把 `ALL.add(new Src("key","名字","接口","根地址"));` 写回 `Sources.java` 的 static 块，`BUILTIN = ALL.size();` 已在那。

- 想换成自己的列表：直接改那一堆 `ALL.add(new Src("key","名字","接口","根地址"))`
- 也可以不改代码：设置页里自己增删（会写 `custom_sources.json` 到私有目录）

## 九、调试

App 里跑着一个 HTTP 服务，`127.0.0.1:8686`，所有功能都有对应接口（共 36 个）：

```
http://127.0.0.1:8686/api/stat             运行状态（源健康/缓存/下载/投屏）
http://127.0.0.1:8686/api/search?kw=xxx    搜索（&fz=1 开模糊，&st=1 只看短剧）
http://127.0.0.1:8686/api/cats             分类表
http://127.0.0.1:8686/api/list?cat=2&pg=1  分类内容
http://127.0.0.1:8686/api/home             推荐页
http://127.0.0.1:8686/api/actor?kw=周星驰  按演员找影片
```

在电脑上调：`adb forward tcp:8686 tcp:8686` 之后直接访问。

WebView 里想看状态：`chrome://inspect`（需要在 WebView 里开调试），或者用 `DomDump.java` 把 DOM 导出来。

## 十、文件清单

```
src/
├── build.py                  构建脚本（真正的逻辑在这）
├── build.bat                 python build.py 的壳
├── adddex.py                 把 classes.dex 塞进 aapt2 产出的 apk
├── AndroidManifest.xml       包名 com.dfy.kx，versionName 5.6.3（563）
├── assets/
│   ├── index.html            整个界面（HTML/CSS/JS 单文件，4051 行）
│   ├── hls.min.js            hls.js 播放内核（Apache-2.0）
│   ├── loading.mp4           进入/刷新时放的静音小动画（142 KB）
│   └── loading.jpg           加载页图
├── res/
│   ├── mipmap-xxhdpi/ic_launcher.png
│   ├── values/strings.xml
│   └── xml/kx_a11y.xml
└── java/com/dfy/kx/          21 个文件，9,297 行
```

| 文件 | 行数 | 干什么 |
|---|---:|---|
| `CoreServer.java` | 1880 | 本机 HTTP 服务（36 个接口），总调度 |
| `Sources.java` | 1250 | 片源：调用/解析/多源聚合/健康检查/自定义源 |
| `MainActivity.java` | 880 | WebView 宿主、JS 桥接、生命周期 |
| `Douban.java` | 769 | 豆瓣榜单 / 搜索 / 演员作品 |
| `DlService.java` | 486 | 离线下载服务（自适应并发 + 断点续传） |
| `Cast.java` | 442 | DLNA 协议 |
| `CastCtl.java` | 436 | 投屏会话状态机 |
| `Cats.java` | 418 | 分类归一 |
| `CastOverlay.java` | 410 | 投屏悬浮遥控胶囊 |
| `Proxy.java` | 376 | 分片代理 + 缓存 + 预取 |
| `KxAccessibility.java` | 348 | 调试用无障碍服务 |
| `DnsPick.java` | 287 | DoH 多解析商 + 实测选最快 IP |
| `Fuzzy.java` | 192 | 模糊匹配 / 纠错相似度 |
| `FastNet.java` | 181 | 直连取片（按优选 IP） |
| `Net.java` | 181 | HTTP 客户端 |
| `DlStore.java` | 190 | 下载任务持久化 |
| `DomDump.java` | 162 | 导出 WebView DOM 供调试 |
| `Device.java` | 155 | 设备信息 |
| `DiskCache.java` | 157 | 磁盘缓存管理 |
| `CastService.java` | 88 | 投屏前台服务 |
| `Log.java` | 9 | 日志 |
