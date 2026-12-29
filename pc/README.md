# 看剧 · 电脑版（Windows）

手机版那套**同一份页面（`assets/index.html`）+ 同一批 Java 后端**（`com.dfy.kx`，跑在 `127.0.0.1:8686`），
只把外壳从「Android WebView」换成「**WinForms + Edge WebView2**」。

为什么不是 Qt/PySide6：随包的 `Qt6WebEngineCore` 不带 H.264 解码器，正片和自带的 `loading.mp4` 都会黑屏；
Edge WebView2 用系统的 Chromium 内核，H.264 / MSE 都支持。

---

## 一、直接用（不用装任何东西）

下 Release 里的 **`kanju-pc-1.1.0-win64.zip`**，解压得到一个 `看剧` 文件夹：

```
看剧\
  看剧.exe          ← 双击这个
  _internal\        运行时、精简 JRE、网页、pylib，全在里面
```

第一次启动慢几秒（解包 + 起后台 Java），之后 2~3 秒出窗口。
- 要求：Windows 10 / 11 64 位（WebView2 用系统自带 Edge 内核）
- 数据写在 exe 旁边的 `app_data\`（收藏、历史、片源配置、缓存、下载的片子），想换配置就删这个目录

---

## 二、它怎么跑起来的

```
kanju_pc.py           窗口（WinForms + Edge WebView2，经 pylib 里的 pythonnet 调 .NET）
   ↓ 起后台
com.dfy.kx.KxPc       本地 HTTP 服务，127.0.0.1:8686
   ↓ 页面
assets\index.html     和手机版同一份页面（宿主再注入 pc.css / pc.js 做桌面适配）
```

后端类（`Cats` / `Douban` / `Sources` / `Proxy` / `DnsPick` / `FastNet` / `Fuzzy` / `DlStore` …）
和手机版是同一套，只改了三处 Android 依赖：`Context/AssetManager → Platform`、`通知/服务 → 普通线程`、
`无障碍/投屏输出 → 空实现`；另加了 `DlnaRenderer`（当 DLNA 接收端）与 `Poster`（封面兜底）。

## 三、目录

| 路径 | 干什么 |
|---|---|
| `java/com/dfy/kx/` | 后端源码（21 个类，含 `KxPc` / `Platform` / `DlnaRenderer` / `Poster`） |
| `assets/` | 页面与资源，与手机版同源 |
| `lib/json.jar` | org.json（Android 自带，桌面要外挂） |
| `pylib/` | pythonnet 3.2 + pywebview + WebView2 互操作 DLL（只在项目目录里，不污染全局 Python） |
| `pc.css` / `pc.js` | 桌面端布局与鼠标键盘交互补丁（宿主在页面加载后注入） |
| `kanju.ico` | 窗口图标 |
| `build_pc.py` / `build.bat` | 一键构建（javac → jlink → PyInstaller → zip） |

产物目录（构建后才有）：`build_tmp/`（中间产物）、`dist/看剧/`（可执行目录）。

## 四、和手机版的差别

| | 手机版 | 电脑版 |
|---|---|---|
| 外壳 | Android WebView | WinForms + Edge WebView2 |
| 布局 | 竖屏，底部 7 个 tab | 左侧固定导航栏（窄窗口自动收成图标栏）、宽屏海报多列网格、右侧 540px 选集抽屉 |
| 鼠标/键盘 | 触摸 | 悬停反馈、滚轮、右键不弹菜单 + 全套快捷键 |
| 投屏 | 投到电视（DLNA 输出） | **反过来**：电脑当 DLNA 渲染端，手机投过来在这里播 |
| 无障碍调试 | 有 | 没有（`/api/a11y/*` 一律返回未开启） |
| 封面兜底 | — | 缺封面时按「豆瓣 rexxar → 豆瓣 suggest → 猫眼」顺序补图 |

### 电脑版特有

- **DLNA 接收**：手机（或任何 DLNA 遥控）发现「看剧 · 这台电脑」后投过来，窗口里直接播放。
  设备描述 `http://<本机IP>:8686/dlna/desc.xml`，控制入口 `/dlna/ctl`，状态 `/api/dlna/state`，
  SSDP 监听 UDP 1900。
- **桌面布局**：左侧固定导航、宽屏多列网格、右侧选集抽屉、详情页独立返回按钮、全局 `pcToast`。
  窗口单实例，重复双击只把已有窗口提到前台。
- **缓冲画面规则**：只有首片初次加载延迟才显示 `loading.jpg`；出画面后中途卡顿/重试/自动换线一律定格最后一帧，
  右上角小胶囊提示「缓冲中…」，不再弹黄图。
- **快捷键**：`←/→` 快退快进 5 秒（Shift ±30 秒）、长按空格 2 倍速、单击画面或 K 播放/暂停、
  双击画面 / F / F11 真全屏、Esc 逐级返回、`↑/↓` 或滚轮调音量、M 静音、N/P 上下集、C 选集、
  Ctrl+K 搜索、? 帮助；`L` 换线菜单、`R` 画面比例（记忆在 `kx_ratio`）。
- **暂停恢复防卡死**：用户主动暂停不触发看门狗；恢复后 7 秒无进度推进先跳过前面 1.6s 内的小分片空洞，
  再用 `hls.startLoad(-1)` 轻推，不强制拆播放器重来。
- **历史/收藏**在 `app_data\webview2_data` 的 localStorage 里，关窗重启都在；关窗口不结束 Java 后台，
  正在进行的离线下载会继续跑完。
- 宿主启动 WebView2 时附加 `--no-sandbox`（受限桌面下渲染进程沙箱会秒崩）和
  `--autoplay-policy=no-user-gesture-required`。

## 五、自己编译

```bat
cd pc
pip install pyinstaller
python build_pc.py --jdk "D:\...\jdk-17" --name kanju-pc-1.1.0-win64 --out ..\dist
```

四步：

| 步 | 干什么 | 产物 |
|---|---|---|
| 1 | `javac` 编译 `java\com\dfy\kx\*.java`（`-cp lib\json.jar`） | `build_tmp\out_kx_pc\` |
| 2 | `jlink --add-modules java.base,java.logging,…` 裁 JRE | `build_tmp\jre\`（~30MB） |
| 3 | `PyInstaller --windowed` 打包（带上 assets / lib / pylib / pc.css / pc.js / 编译产物 / jre） | `dist\看剧\看剧.exe` |
| 4 | 打 zip（顶层是 `看剧` 文件夹） | `kanju-pc-1.1.0-win64.zip` |

打包后资源在 PyInstaller 的 `_MEI` 目录（`sys._MEIPASS`），数据（`app_data`）写在 exe 旁边；
Java 只认 `app_data\assets` 或它的上一级，所以宿主首次启动会把包内 `assets` 拷一份到 `app_data\assets`。

需要：JDK 17（`javac` + `jlink`）、Python 3.10+ 且装了 `pyinstaller`。`pylib/` 已随仓库提供，不用 pip 装。

## 六、许可

MIT，见仓库根目录 [LICENSE](../LICENSE)。`pylib/` 内第三方组件按其原始许可分发
（pythonnet MIT / pywebview BSD-3 / Microsoft WebView2 程序集）。
