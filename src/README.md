# ⚠️ 这里是源码，不是成品

## 只想用的话别下这个目录

**直接拿 APK：** `../apk/kanju-5.6.3.apk`

传到手机装上就能用。不需要 JDK、不需要 Android SDK、不需要懂 Java。

`src/` 是给想研究、想改、想自己构建的人看的 —— 里面是一堆 `.java` 和 `.xml`，没有编译环境下载了也打不开。

---

## 这是什么

「看剧」安卓 App 的完整源码。**不用 Gradle、不用 Android Studio**，JDK + Android SDK 的几个命令行工具直接编出 APK（八步，约 5 秒）。

之所以这么干：整个 App 才 463 KB（21 个 Java 文件 + 一个单文件 HTML），用 Gradle 包一层空壳都比它大。

## 目录

```
src/
├── build.py                       构建脚本（真正干活的）
├── build.bat                      三行壳：python build.py %*
├── adddex.py                      把 classes.dex 塞进 aapt2 产出的 apk
├── BUILD.md                       ★ 编译方法 + 八个坑（先看这个）
├── AndroidManifest.xml            包名 com.dfy.kx，versionName 5.6.3
├── assets/
│   ├── index.html                 全部界面：HTML/CSS/JS 单文件，4051 行
│   ├── hls.min.js                 hls.js 播放内核（第三方，Apache-2.0）
│   ├── loading.mp4                进/刷新时的静音小动画（142 KB）
│   └── loading.jpg                加载页图
├── res/                            图标、字符串、无障碍配置
└── java/com/dfy/kx/               21 个 Java 文件，共 9,297 行
```

## Java 文件干什么

### 核心

| 文件 | 行数 | 干什么 |
|---|---:|---|
| `CoreServer.java` | 1880 | **最核心的一个**。跑在 App 进程里的 HTTP 服务（`127.0.0.1:8686`），36 个接口全在这：搜索、分类、详情、播放地址、图片代理、分片代理、投屏中转、下载管理、设置读写 |
| `Sources.java` | 1250 | 片源管理。采集源管理 + 自定义源；调用、解析、多源并发聚合、同名合并、健康检查 |
| `Cats.java` | 418 | 分类归一。各站分类名/ID 都不一样（「记录片」/「纪录片」、「动画片」/「动漫」），统一映射 |
| `Douban.java` | 769 | 豆瓣：8 个榜单、搜索、演员作品、推荐流 |
| `Fuzzy.java` | 192 | 模糊匹配：相似度、纠错词挑选 |
| `Net.java` | 181 | HTTP 客户端（超时 / 重定向 / 中断感知） |
| `DiskCache.java` | 157 | 磁盘缓存 |
| `Log.java` | 9 | 日志 |

### 播放链路

| 文件 | 行数 | 干什么 |
|---|---:|---|
| `Proxy.java` | 376 | 分片代理 + 缓存 + 后台预取（带 Referer 绕防盗链、同 URL 只拉一次、单变体清单直接下钻） |
| `DnsPick.java` | 287 | DoH 多家解析商 + 实测选最快边缘 IP（缓存 30 分钟，首次不阻塞） |
| `FastNet.java` | 181 | 按优选 IP 直连取片 |

### 界面

| 文件 | 行数 | 干什么 |
|---|---:|---|
| `MainActivity.java` | 880 | WebView 宿主、JS 桥接（24 个方法）、返回键分级、权限、启动流程 |
| `DomDump.java` | 162 | 把 WebView DOM 导成「文本 + 坐标 + 可点击」，给调试用 |
| `KxAccessibility.java` | 348 | 调试用无障碍服务（系统里叫「看剧 · 调试辅助」） |

### 下载

| 文件 | 行数 | 干什么 |
|---|---:|---|
| `DlService.java` | 486 | 离线下载前台服务：自适应并发（仿 dlx 的 conn_sweep，16→256 逐档探）+ 断点续传（`.part` 写完才 rename） |
| `DlStore.java` | 190 | 下载任务持久化，App 重启接着下 |

### 投屏

| 文件 | 行数 | 干什么 |
|---|---:|---|
| `Cast.java` | 442 | DLNA/SSDP：发现设备、拉描述、发 SOAP 指令（播放/暂停/Seek/音量/换集） |
| `CastCtl.java` | 436 | 投屏会话状态机（seek 保护窗口、自动重发） |
| `CastOverlay.java` | 410 | 悬浮遥控胶囊（系统悬浮窗） |
| `CastService.java` | 88 | 投屏前台服务（保活） |

### 其他

| 文件 | 行数 | 干什么 |
|---|---:|---|
| `Device.java` | 155 | 设备信息 |

## 关于那个无障碍服务

源码里**只有一个**跟调试相关的东西：`KxAccessibility.java`，系统里叫「**看剧 · 调试辅助**」。

它是留给人调试用的：界面是 WebView，`adb` / `uiautomator` 抓不到里面任何按钮，有了它才能把元素树（文本 + 坐标 + 可点击）导成 JSON、按坐标点。对应 4 个只监听 `127.0.0.1` 的接口：`/api/a11y/state|dump|tap|scroll`。

**日常使用不需要开**，不开一切功能照常。

只注册一个是无意的吗？不是 —— MagicOS 11（荣耀）限制单个第三方 App 只能注册 1 项无障碍服务，拆多个会在荣耀上静默消失、用户连开关都看不到。

**没有 ADB 控制能力**：源码里不调 `Runtime.exec` / `ProcessBuilder`，也不读 `ADB_ENABLED`。投屏、下载、缓存全在 App 进程内完成。

## 编译

看 [BUILD.md](BUILD.md)。一句话版：

```
python build.py --jdk <JDK17> --bt <build-tools 34.0.0> --jar <android-34\android.jar> --ks my.keystore --kspass 你的密码
```

## 许可

**MIT** —— 可商用，保留署名（版权声明与许可文本）即可，出了事别找我。见仓库根目录的 [LICENSE](../LICENSE)。

第三方：`assets/hls.min.js` 是 [hls.js](https://github.com/video-dev/hls.js)，Apache-2.0，保留它的原始声明。
