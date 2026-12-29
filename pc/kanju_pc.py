# -*- coding: utf-8 -*-
"""
看剧 · 电脑版窗口（原生 WinForms + Edge WebView2）

为什么不用 PySide6/QtWebEngine：打包的 Qt6WebEngineCore 不带 H.264 解码器，
页面和自带 loading.mp4 都无法出画面。WebView2 使用系统 Edge Chromium 内核，
支持 H.264 / MSE。视频流仍由本机 Java 后台 /proxy 转发，页面仍用原 index.html，
播放策略（playAt / startPlay / Hls 参数 / 重试换线 / 自动下一集）保持原样，
这里只提供桌面窗口壳、桌面样式注入和原生文件/全屏能力。
"""
import os
import sys

# 打包后（PyInstaller frozen）：资源在 _MEI 目录，数据（app_data）写在 exe 旁边
if getattr(sys, "frozen", False):
    RES = getattr(sys, "_MEIPASS", os.path.dirname(sys.executable))
    ROOT = os.path.dirname(os.path.abspath(sys.executable))
else:
    RES = ROOT = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(ROOT, "app_data")
PYLIB = os.path.join(RES, "pylib")
if PYLIB not in sys.path:
    sys.path.insert(0, PYLIB)

# WebView2 非托管加载器所在目录（按 CPU 架构选择）
_ARCH = (os.environ.get("PROCESSOR_ARCHITECTURE") or "AMD64").upper()
_NATIVE_DIR = os.path.join(
    PYLIB, "webview", "lib", "runtimes",
    "win-arm64" if "ARM64" in _ARCH else ("win-x86" if _ARCH == "X86" else "win-x64"),
    "native",
)
os.environ["PATH"] = _NATIVE_DIR + os.pathsep + os.environ.get("PATH", "")
try:
    os.add_dll_directory(_NATIVE_DIR)
except Exception:
    pass

import json
import time
import socket
import shutil
import subprocess
import threading
import urllib.request

import clr

clr.AddReference("System.Windows.Forms")
clr.AddReference("System.Drawing")
clr.AddReference(os.path.join(PYLIB, "webview", "lib", "Microsoft.Web.WebView2.Core.dll"))
clr.AddReference(os.path.join(PYLIB, "webview", "lib", "Microsoft.Web.WebView2.WinForms.dll"))

import System.Windows.Forms as WinForms  # noqa: E402
from System import Action, Func, Object, String, Uri  # noqa: E402
from System.Drawing import Color, Icon, Rectangle, Size  # noqa: E402
from System.Threading import Thread, ThreadStart, ApartmentState  # noqa: E402
from System.Threading.Tasks import Task  # noqa: E402
from Microsoft.Web.WebView2.WinForms import CoreWebView2CreationProperties, WebView2  # noqa: E402

LOG_FILE = os.path.join(DATA, "pc.log")
CONFIG_FILE = os.path.join(DATA, "pc_config.json")
PC_CSS_FILE = os.path.join(RES, "pc.css")
PC_JS_FILE = os.path.join(RES, "pc.js")
PORT = 8686
SINGLE_PORT = 18766  # 127.0.0.1 单实例通知端口（进程退出自动释放，不会残留死锁）
WV_DATA_DIR = os.path.join(DATA, "webview2_data")


def log(msg):
    try:
        os.makedirs(DATA, exist_ok=True)
        try:
            if os.path.exists(LOG_FILE) and os.path.getsize(LOG_FILE) > 1024 * 1024:
                os.replace(LOG_FILE, LOG_FILE + ".1")
        except Exception:
            pass
        with open(LOG_FILE, "a", encoding="utf-8") as fp:
            fp.write(time.strftime("%Y-%m-%d %H:%M:%S ") + str(msg) + "\n")
    except Exception:
        pass


def install_hooks():
    import traceback

    def _hook(et, ev, tb):
        txt = "".join(traceback.format_exception(et, ev, tb))
        log("未捕获异常:\n" + txt)
        try:
            WinForms.MessageBox.Show("程序出了个错，详情见\n%s\n\n%s" % (
                LOG_FILE, "".join(traceback.format_exception_only(et, ev)).strip()), "看剧 出错了")
        except Exception:
            pass

    sys.excepthook = _hook
    try:
        threading.excepthook = lambda a: _hook(a.exc_type, a.exc_value, a.exc_traceback)
    except Exception:
        pass


def port_open(port, timeout=0.6):
    s = socket.socket()
    s.settimeout(timeout)
    try:
        s.connect(("127.0.0.1", port))
        return True
    except Exception:
        return False
    finally:
        s.close()


def _find_java():
    cands = [
        os.environ.get("KX_JAVA") or "",
        os.path.join(RES, "jre", "bin", "java.exe"),
        os.path.join(RES, "jre", "bin", "javaw.exe"),
        r"D:\Apps\_apkbuild\jdk-17.0.13+11\bin\java.exe",
    ]
    for c in cands:
        if c and os.path.exists(c):
            return c
    return "java"


def _sync_assets():
    """把 assets 同步到 app_data\\assets（Java 只认 app_data\\assets 或它的上一级）。

    2026-12-29：以前只「目标不存在」才拷 —— 改完 index.html 源码再跑，
    Java 读到的还是 app_data 里的旧副本（短剧的新界面一直不生效）。
    现在比大小和 mtime，源更新了就覆盖。
    """
    try:
        src = os.path.join(RES, "assets")
        dst = os.path.join(DATA, "assets")
        if not os.path.isdir(src):
            return
        os.makedirs(dst, exist_ok=True)
        import shutil
        for f in os.listdir(src):
            s0 = os.path.join(src, f)
            if not os.path.isfile(s0) or ".bak" in f or f.endswith(".pyc"):
                continue
            d0 = os.path.join(dst, f)
            try:
                if os.path.exists(d0) and os.path.getsize(d0) == os.path.getsize(s0) \
                        and os.path.getmtime(d0) >= os.path.getmtime(s0):
                    continue
            except Exception:
                pass
            shutil.copy2(s0, d0)
            log("assets 已同步: %s" % f)
    except Exception:
        pass


# 本次进程拉起的 java 句柄：关窗口要一并带走。
# 不带走的话 8686 会被孤儿 java 一直占着（上次桌面那个文件夹删不掉就是它占着 dll）。
_BACKEND = []


def stop_backend(wait_s=5.0):
    """关窗口时停掉本次拉起的后端；不是本进程拉起的（比如用户手动起的）不动它。"""
    for p in list(_BACKEND):
        try:
            if p.poll() is None:
                p.terminate()
                try:
                    p.wait(timeout=wait_s)
                except Exception:
                    try:
                        p.kill()
                    except Exception:
                        pass
        except Exception:
            pass
        try:
            _BACKEND.remove(p)
        except Exception:
            pass


def _port_owner(port=PORT):
    """谁在占这个端口（返回 pid 字符串，查不到返回空串）。"""
    try:
        out = subprocess.run(["netstat", "-ano", "-p", "TCP"], capture_output=True, timeout=15)
        txt = out.stdout.decode("mbcs", "replace")
        for ln in txt.splitlines():
            if (":%d" % port) in ln and "LISTENING" in ln.upper():
                return ln.split()[-1].strip()
    except Exception as e:
        log("查端口占用失败: %r" % e)
    return ""


def _proc_cmdline(pid):
    """进程命令行（用来判断占口的 java 是不是我们自己这个版本的）。"""
    if not pid:
        return ""
    try:
        out = subprocess.run(["wmic", "process", "where", "processid=%s" % pid, "get", "commandline", "/value"],
                             capture_output=True, timeout=15)
        txt = out.stdout.decode("utf-8", "replace")
        for ln in txt.splitlines():
            if ln.startswith("CommandLine="):
                return ln[len("CommandLine="):].strip()
    except Exception as e:
        log("查进程命令行失败: %r" % e)
    return ""


def _backend_is_ours(pid):
    """占着 8686 的后端是不是「读我们这个 app_data」的那个。
    不是的话说明有别的副本（旧目录、旧版本）的 java 还常驻着 —— 窗口会去它那儿取页面，
    用户看到的就是「最早那个前端设计」。判据：命令行里带本进程的 DATA 绝对路径。"""
    cmd = _proc_cmdline(pid)
    if not cmd:
        return False   # 查不出来就按「不是我们的」处理，宁可重启自己的
    norm = os.path.normcase(cmd.replace("/", "\\"))
    return os.path.normcase(DATA.replace("/", "\\")) in norm


def ensure_backend():
    """后台没起就拉起来。"""
    # 2026-12-29：资源每次都同步（以前只在「后端没起」时才同步；万一端口被旧副本占着，
    # 页面就一直读旧的一份）。_sync_assets 自己比 size+mtime，没变不拷。
    _sync_assets()
    if port_open(PORT):
        pid = _port_owner()
        if _backend_is_ours(pid):
            return None
        log("8686 被别的副本占着 pid=%s，先结束它再拉自己的后端" % (pid or "?"))
        if pid:
            try:
                subprocess.run(["taskkill", "/PID", str(pid), "/F"], capture_output=True, timeout=20)
                time.sleep(0.8)
            except Exception as e:
                log("结束旧后端失败: %r" % e)
        if port_open(PORT):
            log("端口 %d 仍被占用，跳过后端启动" % PORT)
            return None
    flags = 0x00000008 | 0x00000200 if os.name == "nt" else 0
    java = _find_java()
    cp = os.pathsep.join([os.path.join(RES, "out_kx_pc"), os.path.join(RES, "lib", "json.jar")])
    try:
        _logf = open(os.path.join(DATA, "backend.log"), "a", encoding="utf-8", errors="replace")
    except Exception:
        _logf = subprocess.DEVNULL
    p = subprocess.Popen(
        [java, "-cp", cp, "com.dfy.kx.KxPc", DATA], cwd=ROOT,
        stdout=_logf, stderr=_logf, creationflags=flags)
    _BACKEND.append(p)
    log("后台已拉起 pid=%s java=%s" % (p.pid, java))
    t0 = time.time()
    while time.time() - t0 < 30 and not port_open(PORT):
        time.sleep(0.15)
    if not port_open(PORT):
        log("后台 30 秒还没起来（端口 %d）" % PORT)
    return p


def load_export_dir():
    try:
        with open(CONFIG_FILE, encoding="utf-8") as f:
            d = json.load(f)
        p = str(d.get("export_dir") or "")
        return p if p and os.path.isdir(p) else ""
    except Exception:
        return ""


def save_export_dir(path):
    try:
        os.makedirs(os.path.dirname(CONFIG_FILE), exist_ok=True)
        tmp = CONFIG_FILE + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump({"export_dir": path}, f, ensure_ascii=False, indent=2)
        os.replace(tmp, CONFIG_FILE)
    except Exception as e:
        log("保存导出目录失败: %s" % e)


def safe_folder_name(name):
    out = []
    for ch in str(name or ""):
        out.append("_" if ch in '\\/:*?"<>|\r\n' else ch)
    return ("".join(out).strip(" .") or "video")[:80]


def acquire_single_instance(on_show):
    """尝试绑定单实例端口；已被占用则通知已有窗口置前并返回 None。"""
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        srv.bind(("127.0.0.1", SINGLE_PORT))
    except OSError:
        try:
            c = socket.create_connection(("127.0.0.1", SINGLE_PORT), timeout=1.0)
            c.sendall(b"show")
            c.close()
        except Exception as e:
            log("通知已有实例失败: %r" % e)
        try:
            srv.close()
        except Exception:
            pass
        return None
    srv.listen(5)
    srv.settimeout(1.0)
    stopped = threading.Event()

    def loop():
        while not stopped.is_set():
            try:
                conn, _ = srv.accept()
                try:
                    conn.settimeout(1.0)
                    conn.recv(64)
                except Exception:
                    pass
                try:
                    conn.close()
                except Exception:
                    pass
                on_show()
            except socket.timeout:
                continue
            except Exception:
                if stopped.is_set():
                    break

    t = threading.Thread(target=loop, daemon=True)
    t.start()
    return srv, stopped


def _asset_text(path):
    """读桌面版资源文本（pc.css / pc.js），读不到就当空串，绝不让它把启动打断。"""
    try:
        with open(path, encoding="utf-8") as f:
            return f.read()
    except Exception as e:
        log("读取 %s 失败: %r" % (os.path.basename(path), e))
        return ""


def _bootstrap_js():
    """在页面脚本执行前注入 window.KX（JS 侧用 chrome.webview.postMessage 调原生）。"""
    import platform as _platform
    try:
        scr = WinForms.Screen.PrimaryScreen.WorkingArea
        sw, sh = int(scr.Width), int(scr.Height)
    except Exception:
        sw, sh = 1920, 1080
    cfg = {
        "exportDirName": load_export_dir(),
        "version": "PC 2.0",
        "device": {
            "brand": "PC Desktop",
            "model": os.environ.get("COMPUTERNAME", "Windows PC"),
            "rom": "Windows",
            "romVer": _platform.release(),
            "android": _platform.version()[:40],
            "sdk": "WebView2",
            "pxW": sw, "pxH": sh, "dpW": sw, "dpH": sh, "density": 1,
        },
    }
    out = r"""
(function(){
  if (window.KX) return;
  window.__kxPcCfg = %s;
  window.__kxPcState = { exportDirName: window.__kxPcCfg.exportDirName || '', fs: false };
  function send(o){ try { window.chrome.webview.postMessage(o); } catch (e) {} }
  function notify(msg){
    if (window.pcToast) window.pcToast(msg, 2600);
    else { try { tip(msg, 2600); } catch (e) {} }
  }
  window.__kxPcSend = send;
  window.KX = {
    exportDirName: function(){ return (window.__kxPcState && window.__kxPcState.exportDirName) || ''; },
    chooseDir: function(){ send({cmd:'chooseDir'}); },
    exportTask: function(id){ send({cmd:'exportTask', id:String(id || '')}); },
    fullscreen: function(on){ if (!on) send({cmd:'setFullscreen', on:false}); },
    lock: function(){},
    version: function(){ return window.__kxPcCfg.version || 'PC'; },
    deviceInfo: function(){ return JSON.stringify(window.__kxPcCfg.device || {}); },
    a11yOn: function(){ return false; },
    toast: function(m){ notify(m); },
    castFloat: function(){ notify('电脑端可直接在窗口里播放，按 F 切换全屏'); },
    castDiscover: function(){ notify('电脑版暂不支持投出到电视；手机可通过 DLNA 投屏到这台电脑'); }
  };
  if (window.chrome && window.chrome.webview) {
    window.chrome.webview.addEventListener('message', function(ev){
      var d = ev.data || {};
      if (d.type === 'toast') {
        if (window.pcToast) window.pcToast(d.text, d.ms || 3600);
        else notify(d.text);
      } else if (d.type === 'fs') {
        window.__kxPcState.fs = !!d.on;
        var b = document.getElementById('bPcFs');
        if (b) { b.textContent = d.on ? '退出全屏' : '全屏'; b.title = (d.on ? '退出全屏' : '进入全屏') + ' (F)'; }
      } else if (d.type === 'exportDir') {
        window.__kxPcState.exportDirName = d.path || '';
        var pick = document.getElementById('btnPickDir');
        if (pick && pick.parentNode && pick.parentNode.firstElementChild) {
          pick.parentNode.firstElementChild.textContent = d.path ? ('导出目录：' + d.path) : '未选导出目录';
        }
      }
    });
  }
  window.addEventListener('error', function(e){
    send({cmd:'jslog', msg: String(e.message || e) + ' @ ' + String(e.filename || '') + ':' + String(e.lineno || 0)});
  });
  window.addEventListener('unhandledrejection', function(e){
    send({cmd:'jslog', msg: 'unhandledrejection: ' + String(e.reason && (e.reason.stack || e.reason.message) || e.reason)});
  });

  /* 2026-12-29：窗口刚打开会先闪一下「手机版布局」（用户说的最早那个设计）——
     因为 pc.css / pc.js 原来要等 NavigationCompleted 才注入，首帧已经是手机版页面。
     这里用文档创建期的脚本把 pc.css 直接塞进 <head>（页面第一帧就带上桌面样式），
     pc.js 则挂到 DOMContentLoaded 上尽早跑。两处都做了幂等，晚到的注入不会重复执行。 */
  var __pcCss = __PC_CSS__;
  function __pcPutCss(){
    try{
      if(document.getElementById('pc-css')) return;
      var st=document.createElement('style'); st.id='pc-css'; st.textContent=__pcCss;
      (document.head||document.documentElement).appendChild(st);
    }catch(e){}
  }
  function __pcRunJs(){
    try{
      if(window.__kxPcUi) return;
      (new Function(__PC_JS__))();
    }catch(e){ send({cmd:'jslog', msg:'pc.js 早注入失败: '+e}); }
  }
  __pcPutCss();
  if(document.readyState==='loading'){
    document.addEventListener('DOMContentLoaded', function(){ __pcPutCss(); __pcRunJs(); });
  }else{
    __pcPutCss(); __pcRunJs();
  }
})();
""" % json.dumps(cfg, ensure_ascii=False)
    out = out.replace('__PC_CSS__', json.dumps(_asset_text(PC_CSS_FILE), ensure_ascii=False))
    out = out.replace('__PC_JS__', json.dumps(_asset_text(PC_JS_FILE), ensure_ascii=False))
    return out


class DesktopApp:
    def __init__(self):
        self.form = None
        self.wv = None
        self.core = None
        self.keep = []          # 强引用事件委托，防 pythonnet GC 回收回调
        self.js_queue = []
        self.js_lock = threading.Lock()
        self.closed = False
        self.fs_on = False
        self._was_maximized = False
        self._normal_bounds = None
        self._exporting = set()
        self._push_dir_to_js = None
        self._srv = None
        self._srv_stop = None

    # ---------- 非阻塞消息发送 ----------
    def exec_js(self, js):
        with self.js_lock:
            self.js_queue.append(js)

    def post_to_js(self, obj):
        if not self.core:
            return
        payload = json.dumps(obj, ensure_ascii=False)
        try:
            self.core.PostWebMessageAsJson(payload)
        except Exception as e:
            log("PostWebMessageAsJson 失败: %r" % e)

    def toast(self, msg, ms=3600):
        self.post_to_js({"type": "toast", "text": str(msg), "ms": ms})

    def _drain_js_queue(self):
        batch = []
        with self.js_lock:
            if self.js_queue:
                batch = self.js_queue[:]
                self.js_queue = []
        if not batch or not self.core or self.closed:
            return
        for js in batch:
            try:
                self.core.ExecuteScriptAsync(js)
            except Exception as e:
                log("ExecuteScriptAsync 异常: %r" % e)

    # ---------- 原生动作 ----------
    def set_fullscreen(self, on):
        """真全屏：直接铺满当前显示器物理边界 rcMonitor，无标题栏/边框/任务栏/圆角阴影。"""
        if not self.form or self.closed:
            return
        import ctypes

        u32 = ctypes.windll.user32

        class RECT(ctypes.Structure):
            _fields_ = [("left", ctypes.c_long), ("top", ctypes.c_long),
                        ("right", ctypes.c_long), ("bottom", ctypes.c_long)]

        class MONITORINFO(ctypes.Structure):
            _fields_ = [("cbSize", ctypes.c_ulong), ("rcMonitor", RECT),
                        ("rcWork", RECT), ("dwFlags", ctypes.c_ulong)]

        SWP_NOACTIVATE = 0x0010
        SWP_FRAMECHANGED = 0x0020
        SWP_SHOWWINDOW = 0x0040
        SWP_NOZORDER = 0x0004

        u32.MonitorFromWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
        u32.MonitorFromWindow.restype = ctypes.c_void_p
        u32.GetMonitorInfoW.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
        u32.SetWindowPos.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_int, ctypes.c_int,
                                    ctypes.c_int, ctypes.c_int, ctypes.c_uint]
        u32.ShowWindow.argtypes = [ctypes.c_void_p, ctypes.c_int]

        on = bool(on)
        try:
            hwnd = self.form.Handle.ToInt64()
            if on and not self.fs_on:
                self._was_maximized = (self.form.WindowState == WinForms.FormWindowState.Maximized)
                if self.form.WindowState == WinForms.FormWindowState.Normal:
                    self._normal_bounds = self.form.Bounds
                # 去掉边框样式并铺满整块显示器物理范围（含任务栏区域）
                GWL_STYLE = -16
                WS_CAPTION = 0x00C00000
                WS_THICKFRAME = 0x00040000
                WS_BORDER = 0x00800000
                WS_DLGFRAME = 0x00400000
                style = u32.GetWindowLongW(hwnd, GWL_STYLE)
                new_style = style & ~(WS_CAPTION | WS_THICKFRAME | WS_BORDER | WS_DLGFRAME)
                u32.SetWindowLongW(hwnd, GWL_STYLE, new_style)

                mi = MONITORINFO()
                mi.cbSize = ctypes.sizeof(MONITORINFO)
                hmon = u32.MonitorFromWindow(ctypes.c_void_p(hwnd), 2)  # MONITOR_DEFAULTTONEAREST
                u32.GetMonitorInfoW(hmon, ctypes.byref(mi))
                rc = mi.rcMonitor
                u32.SetWindowPos(hwnd, None, rc.left, rc.top, rc.right - rc.left, rc.bottom - rc.top,
                                SWP_NOACTIVATE | SWP_FRAMECHANGED | SWP_SHOWWINDOW | SWP_NOZORDER)
                self.fs_on = True
            elif (not on) and self.fs_on:
                u32.ShowWindow(hwnd, 9)  # SW_RESTORE：解除最大化状态避免边框残留
                self.form.FormBorderStyle = WinForms.FormBorderStyle.Sizable
                u32.SetWindowPos(hwnd, None, 0, 0, 0, 0,
                                SWP_NOACTIVATE | SWP_FRAMECHANGED | SWP_NOZORDER | 0x0001 | 0x0002)  # NOSIZE|NOMOVE
                if self._normal_bounds is not None:
                    b = self._normal_bounds
                    self.form.Bounds = b
                else:
                    self.form.WindowState = WinForms.FormWindowState.Normal
                if self._was_maximized:
                    self.form.WindowState = WinForms.FormWindowState.Maximized
                self.fs_on = False
            else:
                return
        except Exception as e:
            log("切换全屏失败: %r" % e)
        self.post_to_js({"type": "fs", "on": self.fs_on})

    def toggle_fullscreen(self):
        self.set_fullscreen(not self.fs_on)

    def choose_dir(self):
        try:
            start = load_export_dir() or os.path.join(os.path.expanduser("~"), "Videos")
            if not os.path.isdir(start):
                start = os.path.expanduser("~")
            dlg = WinForms.FolderBrowserDialog()
            dlg.Description = "选择视频导出目录"
            dlg.ShowNewFolderButton = True
            try:
                dlg.SelectedPath = start
            except Exception:
                pass
            try:
                ok = dlg.ShowDialog(self.form)
                path = str(dlg.SelectedPath or "")
            finally:
                dlg.Dispose()
            if ok != WinForms.DialogResult.OK or not path:
                return
            save_export_dir(path)
            self.post_to_js({"type": "exportDir", "path": path})
            self.toast("导出目录已设置为：" + path, 4200)
        except Exception as e:
            log("选择导出目录失败: %r" % e)
            self.toast("选择目录失败：" + str(e))

    def export_task(self, task_id):
        task_id = str(task_id or "").strip()
        if not task_id or not task_id.replace("_", "").replace("-", "").isalnum() or len(task_id) > 64:
            self.toast("任务编号无效，无法导出")
            return
        out_dir = load_export_dir()
        if not out_dir or not os.path.isdir(out_dir):
            self.toast("还没选导出目录：请先在下载页点「选择目录」")
            return
        if task_id in self._exporting:
            self.toast("这个任务正在导出中…")
            return
        self._exporting.add(task_id)
        self.toast("开始导出下载内容…")
        threading.Thread(target=self._export_worker, args=(task_id, out_dir), daemon=True).start()

    def _export_worker(self, task_id, out_dir):
        try:
            base_dl = os.path.realpath(os.path.join(DATA, "data", "dl"))
            src = os.path.realpath(os.path.join(base_dl, task_id))
            if os.path.commonpath([base_dl, src]) != base_dl:
                raise ValueError("非法任务路径")
            if not os.path.isfile(os.path.join(src, "index.m3u8")):
                self.toast("本地文件还不完整，等这一集下载完成后再导出")
                return

            label = "task_" + task_id
            try:
                raw = urllib.request.urlopen("http://127.0.0.1:%d/api/dl/list" % PORT, timeout=10).read()
                items = json.loads(raw.decode("utf-8")).get("list", [])
                for it in items:
                    if str(it.get("id")) == task_id:
                        label = (it.get("vodName") or "video") + "_" + (it.get("epName") or task_id)
                        break
            except Exception:
                pass

            dest = os.path.realpath(os.path.join(out_dir, safe_folder_name(label)))
            if os.path.commonpath([os.path.realpath(out_dir), dest]) != os.path.realpath(out_dir):
                raise ValueError("非法导出目录")
            os.makedirs(dest, exist_ok=True)
            files = []
            for name in os.listdir(src):
                if name == "index.m3u8" or (name.lower().endswith(".ts") and not name.endswith(".part")):
                    fp = os.path.join(src, name)
                    if os.path.isfile(fp):
                        files.append((name, fp))
            if len(files) <= 1:
                self.toast("本地没有可导出的分片文件")
                return

            copied, total_bytes = 0, 0
            for name, fp in files:
                dst = os.path.join(dest, name)
                size = os.path.getsize(fp)
                if not (os.path.isfile(dst) and os.path.getsize(dst) == size):
                    shutil.copy2(fp, dst)
                copied += 1
                total_bytes += size
            mb = total_bytes // (1024 * 1024)
            self.toast("已导出 %d 个文件（%dMB）到 %s" % (copied, mb, dest))
            log("导出完成 task=%s files=%d dest=%s" % (task_id, copied, dest))
        except Exception as e:
            log("导出失败 task=%s: %r" % (task_id, e))
            self.toast("导出失败：" + str(e))
        finally:
            self._exporting.discard(task_id)

    def bring_to_front(self):
        if self.form and not self.closed:
            def _bf():
                try:
                    if self.form.WindowState == WinForms.FormWindowState.Minimized:
                        self.form.WindowState = WinForms.FormWindowState.Normal
                    self.form.Show()
                    self.form.TopMost = True
                    self.form.BringToFront()
                    self.form.Activate()
                    timer = WinForms.Timer()
                    timer.Interval = 400
                    def _off(s, e):
                        timer.Stop()
                        try:
                            self.form.TopMost = False
                        except Exception:
                            pass
                        timer.Dispose()
                    timer.Tick += _off
                    self.keep.append(_off)
                    timer.Start()
                except Exception as e:
                    log("置前窗口失败: %r" % e)
            try:
                self.form.BeginInvoke(Action(_bf))
            except Exception:
                pass

    # ---------- WebView2 事件 ----------
    def _on_web_message(self, sender, args):
        try:
            raw = args.get_WebMessageAsJson()
            msg = json.loads(raw)
            if not isinstance(msg, dict):
                return
            cmd = msg.get("cmd")
            if cmd == "chooseDir":
                self.choose_dir()
            elif cmd == "exportTask":
                self.export_task(msg.get("id"))
            elif cmd == "setFullscreen":
                self.set_fullscreen(bool(msg.get("on")))
            elif cmd == "toggleFullscreen":
                self.toggle_fullscreen()
            elif cmd == "jslog":
                log("JS错误: %s" % str(msg.get("msg"))[:600])
        except Exception as e:
            log("WebMessageReceived 处理异常: %r" % e)

    def _inject_desktop_assets(self):
        try:
            css = open(PC_CSS_FILE, encoding="utf-8").read()
        except Exception as e:
            css = ""
            log("读取 pc.css 失败: %r" % e)
        try:
            pcjs = open(PC_JS_FILE, encoding="utf-8").read()
        except Exception as e:
            pcjs = ""
            log("读取 pc.js 失败: %r" % e)
        inject_css = (
            "(function(){var old=document.getElementById('pc-css');if(old)old.parentNode.removeChild(old);"
            "var s=document.createElement('style');s.id='pc-css';s.textContent=%s;"
            "(document.body||document.head).appendChild(s);})();"
        ) % json.dumps(css, ensure_ascii=False)
        self.exec_js(inject_css)
        self.exec_js(pcjs)
        self.post_to_js({"type": "fs", "on": self.fs_on})
        log("已注入 pc.css 与 pc.js")

    def _on_navigation_completed(self, sender, args):
        url = str(self.wv.Source or "")
        ok = bool(args.IsSuccess)
        log("NavigationCompleted ok=%s status=%s url=%s" % (ok, args.WebErrorStatus, url))
        if ok and url.startswith("http://127.0.0.1:%d/" % PORT):
            self._inject_desktop_assets()

    def _on_init_completed(self, sender, args):
        try:
            if not bool(args.IsSuccess):
                log("WebView2 初始化失败: %s" % args.InitializationException)
                return
            core = self.wv.CoreWebView2
            self.core = core
            st = core.Settings
            st.IsScriptEnabled = True
            st.IsWebMessageEnabled = True
            st.IsBuiltInErrorPageEnabled = True
            st.AreDevToolsEnabled = True
            st.AreDefaultContextMenusEnabled = True
            st.IsZoomControlEnabled = False
            st.IsSwipeNavigationEnabled = False

            core.WebMessageReceived += self._on_web_message
            core.NavigationCompleted += self._on_navigation_completed
            self.keep.extend([self._on_web_message, self._on_navigation_completed])

            def _nav_after_boot(task):
                def _go():
                    try:
                        self.wv.Source = Uri("http://127.0.0.1:%d/" % PORT)
                    except Exception as e:
                        log("初始导航失败: %r" % e)
                try:
                    self.form.BeginInvoke(Action(_go))
                except Exception as e:
                    log("BeginInvoke 导航失败: %r" % e)
                return None

            t_cb = Action[Task](_nav_after_boot)
            self.keep.append(_nav_after_boot)
            self.keep.append(t_cb)
            task = core.AddScriptToExecuteOnDocumentCreatedAsync(_bootstrap_js())
            task.ContinueWith(t_cb)
        except Exception as e:
            log("_on_init_completed 异常: %r" % e)

    # ---------- 窗口与消息泵 ----------
    def run(self):
        WinForms.Application.EnableVisualStyles()
        WinForms.Application.SetCompatibleTextRenderingDefault(False)

        form = WinForms.Form()
        self.form = form
        form.Text = "看剧"
        form.StartPosition = WinForms.FormStartPosition.CenterScreen
        scr = WinForms.Screen.PrimaryScreen.WorkingArea
        w = min(1440, max(980, int(scr.Width) - 80))
        h = min(900, max(640, int(scr.Height) - 80))
        form.Width = w
        form.Height = h
        form.MinimumSize = Size(min(960, max(800, int(scr.Width) - 60)), min(600, max(520, int(scr.Height) - 60)))
        icon_path = os.path.join(RES, "kanju.ico")
        if os.path.exists(icon_path):
            form.Icon = Icon(icon_path)
        form.BackColor = Color.FromArgb(255, 13, 16, 23)
        try:
            import ctypes as _ct
            # Windows 10/11 深色标题栏（属性 20 兼容新版本，19 兼容旧版本）
            for _attr in (20, 19):
                _v = _ct.c_int(1)
                _ct.windll.dwmapi.DwmSetWindowAttribute(_ct.c_void_p(form.Handle.ToInt64()), _attr, _ct.byref(_v), 4)
        except Exception:
            pass

        wv = WebView2()
        self.wv = wv
        wv.Dock = WinForms.DockStyle.Fill
        wv.DefaultBackgroundColor = Color.FromArgb(255, 13, 16, 23)
        props = CoreWebView2CreationProperties()
        os.makedirs(WV_DATA_DIR, exist_ok=True)
        props.UserDataFolder = WV_DATA_DIR
        props.set_IsInPrivateModeEnabled(False)
        # --no-sandbox：宿主在受限桌面环境下渲染进程沙箱会秒崩（实测 RenderProcessExited/Crashed）
        args = "--no-sandbox --disable-gpu-sandbox --autoplay-policy=no-user-gesture-required --disable-features=ElasticOverscroll"
        dev_port = os.environ.get("KX_DEVTOOLS_PORT")
        if dev_port:
            args += " --remote-debugging-port=" + str(int(dev_port))
        props.AdditionalBrowserArguments = args
        wv.CreationProperties = props
        form.Controls.Add(wv)

        wv.CoreWebView2InitializationCompleted += self._on_init_completed
        self.keep.append(self._on_init_completed)

        timer = WinForms.Timer()
        timer.Interval = 50
        _tick = lambda s, e: self._drain_js_queue()
        timer.Tick += _tick
        self.keep.extend([timer, _tick])
        timer.Start()

        def _on_closed(s, e):
            self.closed = True
            try:
                timer.Stop()
            except Exception:
                pass
            try:
                if self._srv:
                    self._srv.close()
            except Exception:
                pass
            if self._srv_stop:
                self._srv_stop.set()
            try:
                wv.Dispose()
            except Exception:
                pass
            try:
                stop_backend()
            except Exception:
                pass
            log("窗口已关闭（已停掉本次拉起的 java 后台）")

        form.FormClosed += _on_closed
        self.keep.append(_on_closed)

        # 单实例：绑定本地端口，后续双击只把窗口提到前台
        res = acquire_single_instance(self.bring_to_front)
        if res is None:
            log("已有实例运行，本实例退出")
            stop_backend()
            return
        self._srv, self._srv_stop = res

        wv.EnsureCoreWebView2Async(None)
        log("主窗口启动 WebView2 内核 分辨率=%dx%d" % (w, h))
        WinForms.Application.Run(form)
        os._exit(0)


def main():
    os.makedirs(DATA, exist_ok=True)
    ensure_backend()
    app = DesktopApp()
    t = Thread(ThreadStart(app.run))
    t.IsBackground = True
    t.SetApartmentState(ApartmentState.STA)
    t.Start()
    t.Join()


if __name__ == "__main__":
    install_hooks()
    log("启动 kanju_pc.py (WebView2 原生宿主) ROOT=%s" % ROOT)
    try:
        main()
    except SystemExit:
        raise
    except BaseException:
        import traceback
        log("启动/运行失败:\n" + traceback.format_exc())
        raise
