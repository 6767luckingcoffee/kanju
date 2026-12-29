# 看剧 · 影视聚合 App（安卓手机版 + Windows 电脑版）

一个装在自己设备上的影视聚合程序：**它自己不存任何片**，而是把公开的「苹果 CMS 采集站」接口
聚合起来，搜一次并发去问所有站，把结果去重合并成「一部片多条线路」，挑最快的那条播放。

手机版和电脑版**共用同一份界面（单文件 `index.html`）和同一套 Java 后端**，只是外壳不同：
手机上外壳是 Android WebView，电脑上是 WinForms 窗口 + Edge WebView2。

> ⚠️ **本仓库不带任何内置片源**。`Sources.java` 里 `ALL` 是空的，装完是「零源」状态 ——
> 采集站地址请从下面这份清单里挑，装进设置页「自定义源」里用（见第四节）。

---

## 一、目录里有什么

| 目录 / 文件 | 是什么 |
|---|---|
| `apk/kanju-5.6.3.apk` | **手机成品**，约 465 KB，拷到手机装上就能用（Android 7.0+） |
| `src/` | **手机版完整工程**（21 个 Java 文件 + 单文件前端 + 构建脚本 `build.py`） |
| `pc/` | **电脑版完整工程**（同一批 Java + 同一份前端 + `build_pc.py` 一键打包） |
| `LICENSE` | MIT —— 可商用，保留署名即可 |

只想要能跑的程序：

- **手机**：下 `apk/kanju-5.6.3.apk`，上传到手机点安装，桌面出现「看剧」。
- **电脑**：下 Release 里的 `kanju-pc-1.2.2-win64.zip`，解压得到一个 `看剧` 文件夹，双击 `看剧.exe`。
  **不用装 Python、不用装 Java**（精简 JRE 和运行时都打包在里面）。
  第一次启动慢几秒，之后 2~3 秒出窗口；数据写在 exe 旁边的 `app_data\`。

源码可以完全不管。

---

## 二、装

### 手机版

1. 把 `apk/kanju-5.6.3.apk` 传到手机（数据线、QQ、微信、网盘都行）
2. 点开，系统提示「未知来源」时允许一次
3. 桌面出现「看剧」

首次启动会要两个权限，都给一下：**通知**（下载/投屏要挂常驻通知，不然系统几分钟就把后台掐了）、
**悬浮窗**（投屏遥控胶囊用）。覆盖安装会重置悬浮窗权限，装完看不到胶囊去 系统设置 → 应用 → 看剧 → 权限 里再开一次。

### 电脑版

解压 `kanju-pc-1.2.2-win64.zip`：

```
看剧\
  看剧.exe          ← 双击这个
  _internal\        运行时、精简 JRE、网页、前端库，全在里面
```

要求 Windows 10 / 11 64 位（WebView2 用系统自带的 Edge 内核）。**别把 `看剧.exe` 单独拖出来**，它要和 `_internal` 待在一起。

---

## 三、第一次用（零源 → 加源）

装完是**零源**：搜不到东西不是坏了，是还没加采集站。

**设置页（右上角 ⚙）→ 自定义源**，把下面这份清单里的地址粘进去。三种写法都认，程序自动补全：

```
caiji.moduapi.cc
https://caiji.moduapi.cc/api/
https://caiji.moduapi.cc/api.php/provide/vod
```

每条源都有健康状态（自动探活，连续失败会标灰并暂时不参与搜索）。自己加的随时能删。

### 其它设置项

- **只看自己加的源** / **模糊匹配**（默认开，打错一个字也能搜到，「庆于年」→《庆余年》）
- 每条源都能看到延迟与健康状态

---

## 四、采集站清单（自己挑着加）

下表是历史上逐个实测过「`ac=list` 有分类、`ac=videolist` 有列表、带海报、能取到 m3u8 线路」的
公开苹果 CMS 采集站。**第三方站点的存活率很低**（一批一百多个候选里能用的往往不到一半），
所以这份表要当成「参考起点」，不是保证长期可用 —— 用之前自己验一下。

| # | 名称 | 采集接口 | 实测延迟 |
|---:|---|---|---|
| 1 | 魔都 | `https://caiji.moduapi.cc/api.php/provide/vod` | — |
| 2 | 非凡 | `https://api.ffzyapi.com/api.php/provide/vod` | — |
| 3 | 红牛 | `https://www.hongniuzy2.com/api.php/provide/vod` | — |
| 4 | 百度 | `https://api.apibdzy.com/api.php/provide/vod` | — |
| 5 | 无尽 | `https://api.wujinapi.com/api.php/provide/vod` | — |
| 6 | 如意 | `https://bycj.rytvapi.com/api.php/provide/vod` | — |
| 7 | 蘑菇 | `https://caiji.mgzyapi.com/api.php/provide/vod` | — |
| 8 | 360 | `https://360zyzz.com/api.php/provide/vod` | — |
| 9 | 蓝调 | `https://lovedan.net/api.php/provide/vod` | — |
| 10 | 花花 | `https://hhzyapi.com/api.php/provide/vod` | — |
| 11 | 虎牙 | `https://www.huyaapi.com/api.php/provide/vod` | — |
| 12 | 光速 | `https://api.guangsuapi.com/api.php/provide/vod` | — |
| 13 | 优酷 | `https://api.ukuapi88.com/api.php/provide/vod` | — |
| 14 | JACloud | `http://154.219.117.232:9981/jacloudapi.php/provide/vod` | 201ms |
| 15 | 极速 | `http://caiji.jjzyapi.com/api.php/provide/vod` | 615ms |
| 16 | 金鹰 | `https://jyzyapi.com/provide/vod` | 769ms |
| 17 | 剧亮 | `https://api.juliang.live/api/provide/vod` | 876ms |
| 18 | 天翼 | `http://tyyszy.com/api.php/provide/vod` | 902ms |
| 19 | 爱奇艺 | `https://iqiyizyapi.com/api.php/provide/vod` | 1008ms |
| 20 | 量子 | `https://lzzyapi.com/api.php/provide/vod` | 1078ms |
| 21 | 暴风 | `https://apibfzy.com/api.php/provide/vod` | 1340ms |
| 22 | 速播 | `https://subocj.com/api.php/provide/vod` | 1390ms |
| 23 | WSY | `https://api.wsyzy.net/api.php/provide/vod` | 1479ms |
| 24 | 电影天堂 | `https://api.dyttcj.com/api.php/provide/vod` | 1564ms |
| 25 | 母鸡 | `https://mujiziyuan00.com/api.php/provide/vod` | 1762ms |
| 26 | 1080 | `https://api.yyzy-tv.vip/inc/apijson.php` | 1786ms |
| 27 | 牛牛 | `https://api.niuniuzy.me/api.php/provide/vod` | 2230ms |
| 28 | 厂长 | `https://api.changzhang.tv/api.php/provide/vod` | 2814ms |
| 29 | 极速2 | `https://jszyapicj.com/api.php/provide/vod` | 3247ms |
| 30 | 鸭鸭 | `https://cj.yayazy.net/api.php/provide/vod` | 5962ms |

### 自己验一条源能不能用

浏览器直接打开：

```
https://某域名/api.php/provide/vod/?ac=videolist&wd=测试
```

回一坨 JSON、里面有 `"list":[...]` 且每条带 `vod_play_url` → 能用；回 HTML / 跳验证码 / 超时 → 不能用。

### 找源时的坑

1. 分类参数是 **`t=`**，不是 `type_id=`。后者会被大部分源忽略，返回「最新更新」冒充分类
2. 只有 **`ac=detail`** 才带播放地址，`ac=list` 只有摘要
3. 各源的**分类 ID 含义完全不同**，不能写死
4. 同一部片在不同源叫不同名字（《流浪地球2》/《流浪地球Ⅱ》），要模糊匹配才能合并
5. 存活率很低，别指望找到「长期稳定」的源

---

## 五、能干什么

### 推荐（首页）

10 块内容一次拉齐（约 1 秒）：豆瓣猜你喜欢（可「换一批」）、豆瓣高分/喜剧/科幻/爱情、
猫眼热映/即将上映/最受期待、豆瓣新片榜、豆瓣剧集推荐。

### 影片库

左边一列分类标签（33+），右边三列海报，两边各滚各的。分类是跨源归一后的结果
（「记录片」和「纪录片」、「动画片」和「动漫」会合到一起）。下拉刷新、每次进来按种子洗牌不重样、滚到底自动加载下一页。

### 搜索

- **搜索影片**：全站搜片名，多源并发、同名片跨源合并成多线路，10 秒没结果直接说找不到
- **按演员找影片**：输入演员/导演名 → 豆瓣人物 → 这个人的全部作品（年份、饰演角色、评分）
- 联想词与历史贴着搜索框下拉

### 榜单

豆瓣 8 个榜（Top250、正在上映、实时热门、一周口碑、华语口碑……），数据磁盘缓存 2 小时，海报预热本地，二次进入 22ms。

### 短剧

竖屏全屏播放，**上滑=下一集 / 下滑=上一集**（滑到末集再上滑才换下一部，滑到第 1 集再下滑才回上一部）、
右上角「选集」抽屉（也可从播放页外的选集按钮进）、轻点暂停、长按 2 倍速、底部进度条（热区放大 10 倍）、播完自动下一集。

电脑版：滚轮 / ↑↓ / 右侧按钮=换集，`C` 或右上「选集」=选集抽屉。

### 播放

倍速 0.5×–2.0×、选集、自动下一集、断点续播、同片多线路随意切。
背后：**分片代理 + 并发预取 + 磁盘/内存双缓存 + DNS 优选 IP**。

### 离线下载

自适应并发（16→32→64→128→256 逐档试，回落就锁档）+ 断点续传（分片先写 `.part` 再 rename）；
前台服务 + 常驻通知；下载页显示速度、连接数、ETA。

### 投屏（手机版）

播放页点「投屏」→ 自动找同一 WiFi 下的电视/盒子 → 投上后手机上出现**悬浮遥控胶囊**。
老电视不认 HLS 的，开「兼容模式」整集拼成一条 MPEG-TS。

### 电脑版的差异

| | 手机版 | 电脑版 |
|---|---|---|
| 外壳 | Android WebView | WinForms + Edge WebView2（H.264 可硬解） |
| 布局 | 竖屏，底部 7 个 tab | 海报网格 150px 自适应多列，正文宽 1240px 居中，底部 tab 收成居中圆角条 |
| 鼠标 | 触摸 | 悬停反馈、滚轮、右键不弹菜单 |
| 投屏 | 投到电视（DLNA 输出） | **反过来**：电脑当 DLNA 渲染端，手机投到电脑上播 |
| 无障碍调试 | 有 | 没有（接口一律返回未开启） |
| 封面兜底 | — | 缺封面时按「豆瓣 rexxar → 豆瓣 suggest → 猫眼」顺序补图 |

---

## 六、技术栈

- **App**：Java 8 语法，无第三方依赖；手工链 `aapt2 → javac → d8 → zipalign → apksigner`（见 `src/BUILD.md`）
- **电脑版**：Java 后端 + Python（pythonnet / pywebview）壳 + 精简 JRE（jlink），PyInstaller 打成目录 + zip
- **前端**：单文件 `index.html`（约 200 KB，HTML/CSS/JS 全在里面）+ `hls.min.js`（Apache-2.0）
- **接口**：36 个本机 HTTP 接口，监听 `127.0.0.1:8686`
- **体积**：APK ≈ 465 KB

---

## 七、它在背后干了什么

### 1. 分片代理与并发预取

源站**对单连接限速**（实测 30–100 KB/s）。所以 `Proxy` 拦下播放器的每一次分片请求、**带 Referer 转发**
（绕绝大多数防盗链）改写到内存/磁盘缓存；后台**预取池**提前把后续分片拉好（同一片第二次访问 3.6 秒 → 72 毫秒）；
**同一 URL 只拉一次**（per-URL 锁）；主清单只有单个变体时直接下钻拉媒体清单。

### 2. DNS 优选

走 DoH 同时问多家解析商拿多个边缘 IP，再实测挑最快的：第一次遇到新域名**不阻塞**（先用系统 DNS 连上），
后台测完后续分片自动切到快节点，结果按 host 缓存 30 分钟。不改系统 DNS 设置。

### 3. 自适应并发

下载分片时按档位试 16→32→64→128→256，某档提升 <15% 就停（拿的是字节数，不是完成分片数）。

### 4. 多源聚合搜索

线程池 64 并发打全部源；同名片跨源合并（标题归一 + 年份 + 视频大类），线路挂在不同源上，
点哪条用哪条的地址与 Referer；分类归一在 `Cats`；源健康检查，挂了自动标灰并踢出当轮搜索。

### 5. 豆瓣/猫眼的坑

豆瓣 rexxar 接口限流凶（403 一次冷却 90 秒）做了降级；猫眼图床 `p0.pipi.cn` 的 URL 必须带 `?imageMogr2/...`
尾巴，截掉直接 400 —— 拼了 `thumbnail/300x/quality/80`，单张 900KB → 27KB。

---

## 八、权限与隐私

| 权限 | 为什么要 |
|---|---|
| INTERNET / ACCESS_NETWORK_STATE | 抓采集站、豆瓣、猫眼 |
| FOREGROUND_SERVICE(+DATA_SYNC) | 下载、投屏保活 |
| POST_NOTIFICATIONS | 挂常驻通知 |
| WAKE_LOCK | 下载时别睡过去 |
| SYSTEM_ALERT_WINDOW | 投屏遥控胶囊 |

**不要**存储权限（用系统文件选择器）、不要通讯录、不要定位。
**没有任何上报**。收藏、历史、搜索记录、片源配置、缓存全在本机。对外请求只有三个去向：
你自己配的采集站、豆瓣、猫眼。

### 关于那个无障碍服务

App 里注册了**一个**无障碍服务，系统里显示为「**看剧 · 调试辅助**」，是留给人调试用的
（界面是 WebView，`adb` / `uiautomator` 抓不到里面任何按钮）。**日常使用完全不需要开**，不开不影响任何功能，
不读输入、不上传任何东西。对应四个只监听 `127.0.0.1` 的接口：`/api/a11y/state|dump|tap|scroll`。

只注册一个是有原因的：MagicOS（荣耀）限制单个第三方 App 只能注册 1 项无障碍服务。

**没有 ADB 控制能力**：源码里不调 `Runtime.exec` / `ProcessBuilder`，也不读 `ADB_ENABLED`。

---

## 九、本机接口（调试 / 二次开发）

App 里跑着一个 HTTP 服务 `127.0.0.1:8686`，`adb forward tcp:8686 tcp:8686` 后可直接在电脑上 curl。

| 接口 | 作用 |
|---|---|
| `/api/stat` `/api/health` `/api/device` | 运行状态、源健康、设备信息 |
| `/api/search?kw=&st=&only=&fz=` | 搜索（`st=1` 只搜短剧，`only=1` 只走自己的源，`fz=1` 开模糊） |
| `/api/suggest?kw=` `/api/actor?kw=` | 搜索联想、按演员找影片 |
| `/api/home?n=` | 推荐页 10 块内容 |
| `/api/cats` `/api/scats` `/api/list` | 分类表、短剧分类、分类内容 |
| `/api/detail` `/api/play` | 详情（线路/分集）、取播放地址 |
| `/api/rank` `/api/rank/colls` | 豆瓣榜单 / 榜单列表 |
| `/api/rec` `/api/random` | 推荐流 / 随便看 |
| `/api/sources` `/api/src/add` `/api/src/check` `/api/src/del` | 片源增删查 |
| `/api/dl/*` | 下载管理 |
| `/api/cast/*` | 投屏 |
| `/api/a11y/*` `/api/dom` | 无障碍调试 |

---

## 十、自己编译

### 手机版

```bat
cd src
python build.py --jdk <JDK17> --bt <build-tools 34.0.0> --jar <android-34\android.jar> ^
                --ks my.keystore --kspass 你的密码 --out kanju.apk
```

八步手工链，全程约 5 秒。细节与八个坑见 [`src/BUILD.md`](src/BUILD.md)。

### 电脑版

```bat
cd pc
pip install pyinstaller
python build_pc.py --jdk <JDK17> --name kanju-pc-1.2.2-win64 --out ..\dist
```

四步：`javac` → `jlink` 裁 JRE → `PyInstaller` 打包 → 打 zip（顶层是 `看剧` 文件夹）。
`pc/pylib/` 里已经带了壳需要的 pythonnet / pywebview（含 WebView2 的 .NET 程序集与加载器）。
细节见 [`pc/README.md`](pc/README.md)。

---

## 十一、常见问题

**Q：打开是空的 / 搜不到东西？**
A：本仓库版本**零源**，先去设置页加采集站（见第四节），再看源健康状态是不是绿的。

**Q：搜索没结果？**
A：确认开了「模糊匹配」；确认源是绿的；关键词换个说法。

**Q：播放卡 / 一直转圈？**
A：换线路。同一部片通常有好几个源。源站限速是根因，App 这边能做的是并发和缓存。

**Q：为什么每次看到的电影不一样？**
A：故意的。首页/影片库每次进来按种子洗牌取 60 条。

**Q：下载的片子在哪？**
A：默认在 App 私有目录，卸载一起删。想放别处就在下载设置里点「选目录」。

**Q：投屏搜不到设备？**
A：确认手机和电视在同一个 WiFi。重搜几次，SSDP 本来就会丢包。有些电视得手动开「DLNA / 媒体共享」。

**Q：装新版后遥控胶囊不见了？**
A：覆盖安装会重置悬浮窗权限，去 设置 → 应用 → 看剧 → 权限 里再开一次。

**Q：才 465 KB？真的假的。**
A：真的。没有图片资源、没有第三方依赖，界面就一个 `index.html`。

---

## 十二、免责声明

本项目**不提供、不存储、不托管任何视频内容**。程序只是一个播放器外壳，**片源全部来自用户自行添加的第三方公开站点**，
本仓库不内置任何站点地址以外的内容，也不对第三方站点的合法性、可用性、安全性负责。

请自行判断使用风险，遵守你所在地区的法律法规。技术学习交流用。

---

## 十三、许可

**MIT** —— 可商用，**必须保留署名**（版权声明与许可文本）。全文见 [LICENSE](LICENSE)。

第三方：`assets/hls.min.js` 是 [hls.js](https://github.com/video-dev/hls.js)（Apache-2.0，保留其原始声明）；
`pc/pylib/` 里含 [pythonnet](https://github.com/pythonnet/pythonnet)（MIT）、
[pywebview](https://github.com/r0x0r/pywebview)（BSD-3）、
Microsoft WebView2 的 .NET 程序集（按其原始许可分发）。
