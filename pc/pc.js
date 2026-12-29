/* 看剧 · 电脑窗口交互适配
   只在外层补充桌面鼠标/键盘操作与原生窗口能力，不覆盖 playAt/startPlay/Hls/选集/线路逻辑。 */
(function () {
  if (window.__kxPcUi) return;
  window.__kxPcUi = true;

  function q(id) { return document.getElementById(id); }
  function on(el, ev, fn, opt) { if (el) el.addEventListener(ev, fn, opt || false); }
  function clickId(id) { var el = q(id); if (el) el.click(); }

  document.documentElement.classList.add('pc-desktop');
  if (document.body) document.body.classList.add('pc-desktop');
  else on(window, 'DOMContentLoaded', function () { document.body.classList.add('pc-desktop'); });

  /* ---------- 通用轻提示（原 tip() 画在播放层内部，离开播放器就看不到） ---------- */
  var toastEl = document.createElement('div');
  toastEl.id = 'pcToast';
  document.body.appendChild(toastEl);
  var toastTimer = 0;
  window.pcToast = function (msg, ms) {
    if (!msg) return;
    toastEl.textContent = String(msg);
    toastEl.classList.toggle('inPlayer', !!(q('pv') && q('pv').classList.contains('show')));
    toastEl.classList.add('on');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { toastEl.classList.remove('on'); }, ms || 2600);
  };

  window.__kxPcSetFs = function (onState) {
    var msg = (onState === null) ? { cmd: 'toggleFullscreen' } : { cmd: 'setFullscreen', on: !!onState };
    if (typeof window.__kxPcSend === 'function') {
      window.__kxPcSend(msg);
    } else if (window.chrome && window.chrome.webview) {
      window.chrome.webview.postMessage(msg);
    }
  };
  window.__kxPcSetFsState = setFsState;
  function setFsState(v) {
    window.__kxPcState = window.__kxPcState || {};
    window.__kxPcState.fs = !!v;
    var b = q('bPcFs');
    if (b) { b.textContent = v ? '退出全屏' : '全屏'; b.title = (v ? '退出全屏' : '进入全屏') + ' (F)'; }
  }

  /* 原页面每次播放/退出都会 nat('fullscreen', ...)，把退出全屏接回窗口，
     但进入播放时不强制抢走用户的窗口状态（桌面窗口本身已有干净边框）。 */
  if (window.KX) {
    window.KX.fullscreen = function (onFs) { if (!onFs && window.__kxPcSetFs) window.__kxPcSetFs(false); };
    window.KX.toast = function (m) { window.pcToast(m); };
  }

  /* ---------- 左侧桌面壳（插在 #tab 外，绝不改变 #tab.children 的顺序） ---------- */
  var tab = q('tab');
  if (tab && !document.querySelector('.pcSideBrand')) {
    var brand = document.createElement('div');
    brand.className = 'pcSideBrand';
    brand.innerHTML = '<div class="pcLogo">剧</div><div><b>看剧</b><small>DESKTOP</small></div>';
    document.body.insertBefore(brand, tab);

    var foot = document.createElement('div');
    foot.className = 'pcSideFoot';
    foot.innerHTML =
      '<div class="pcDlnaCard" id="pcDlnaCard" title="DLNA 接收端状态（点击查看投屏方法）">' +
        '<span class="pcDlnaDot"></span>' +
        '<div class="pcDlnaTxt"><b id="pcDlnaName">投屏接收…</b><small id="pcDlnaSub">检测中</small></div>' +
      '</div>' +
      '<div class="pcKeyBtn" id="pcHelpBtn" title="查看鼠标与键盘快捷键"><kbd>?</kbd><span>快捷键与操作说明</span></div>' +
      '<small>Esc 返回上一级</small>';
    document.body.appendChild(foot);
    on(q('pcHelpBtn'), 'click', function () { toggleHelp(); });
    initDlnaCard();

    var tabs = tab.querySelectorAll('.tb');
    for (var ti = 0; ti < tabs.length; ti++) {
      var label = tabs[ti].querySelector('span');
      if (label) tabs[ti].title = label.textContent;
    }
  }

  /* 桌面顶栏常驻：保留原滚动加载、回顶按钮逻辑，只不让手机自动收起顶栏。 */
  if (typeof window.applyTopOffset === 'function' && !window.__kxPcOffsetWrapped) {
    var origApplyTop = window.applyTopOffset;
    window.__kxPcOffsetWrapped = true;
    window.applyTopOffset = function () {
      var t = q('top'), c = q('cats');
      if (t) t.classList.remove('hide');
      if (c) c.classList.remove('hide');
      return origApplyTop.apply(this, arguments);
    };
    if (typeof window.relayoutSoon === 'function') window.relayoutSoon();
  }

  q('btnSet') && (q('btnSet').title = '设置与片源管理');
  q('btnRefresh') && (q('btnRefresh').title = '刷新当前列表');

  /* ---------- DLNA 接收端状态卡与使用说明 ---------- */
  var dlnaModal;
  function initDlnaCard() {
    dlnaModal = document.createElement('div');
    dlnaModal.id = 'pcDlnaModal';
    dlnaModal.className = 'pcDlnaMask';
    dlnaModal.innerHTML =
      '<div class="pcDlnaBox">' +
        '<div class="pcDlnaHd"><b>投屏接收（DLNA）</b><span class="pcDlnaX" id="pcDlnaX">✕</span></div>' +
        '<div class="pcDlnaStat" id="pcDlnaStat"></div>' +
        '<div class="pcDlnaSteps">' +
          '<div class="pcDlnaStepT">怎么从手机投到这台电脑：</div>' +
          '<ol><li>手机和这台电脑连接<strong>同一个 WiFi</strong>（电脑开的热点也可以）。</li>' +
          '<li>在手机「看剧」里打开一集播放，点控制栏的<strong>「投屏」</strong>按钮。</li>' +
          '<li>在设备列表里选择<strong>「看剧 · 这台电脑」</strong>，画面就会在这台电脑上全屏播放。</li></ol>' +
        '</div>' +
        '<div class="pcDlnaNote">提示：接收端随后台一直运行，不用打开本窗口也会应答手机搜索（关窗后 Java 后台常驻）。投屏画面弹出时，按空格暂停/继续，左右方向键快退快进 10 秒，Esc 关闭投屏画面。</div>' +
      '</div>';
    document.body.appendChild(dlnaModal);
    on(q('pcDlnaX'), 'click', function () { dlnaModal.classList.remove('on'); });
    on(dlnaModal, 'click', function (e) { if (e.target === dlnaModal) dlnaModal.classList.remove('on'); });
    on(q('pcDlnaCard'), 'click', function () {
      dlnaModal.classList.add('on');
      refreshDlnaCard();
    });

    function refreshDlnaCard() {
      fetch('/api/dlna/state').then(function (r) { return r.json(); }).then(function (j) {
        var nameEl = q('pcDlnaName'), subEl = q('pcDlnaSub'), card = q('pcDlnaCard'), stat = q('pcDlnaStat');
        if (!card || !j) return;
        var ip = j.ip || '本机';
        if (j.has) {
          card.classList.add('casting');
          if (nameEl) nameEl.textContent = '正在接收投屏';
          if (subEl) subEl.textContent = j.title || '手机投屏中';
        } else {
          card.classList.remove('casting');
          card.classList.toggle('on', !!j.on);
          if (nameEl) nameEl.textContent = '投屏接收已开启';
          if (subEl) subEl.textContent = '设备名：看剧 · 这台电脑';
        }
        if (stat) {
          stat.innerHTML = '<span class="pcDlnaPill ' + (j.on ? 'ok' : 'bad') + '">' + (j.on ? '运行中' : '未开启') + '</span>' +
            '<span>设备名：<b>看剧 · 这台电脑</b></span><span>局域网地址：<b>' + ip + ':' + (j.port || 8686) + '</b></span>';
        }
      }).catch(function () {
        var nameEl = q('pcDlnaName');
        if (nameEl) nameEl.textContent = '投屏接收未连接';
      });
    }
    refreshDlnaCard();
    setInterval(refreshDlnaCard, 4000);
  }

  /* ---------- 详情页明确返回入口（原页面只有手机系统返回键能退） ---------- */
  var detail = q('detail');
  if (detail && !q('pcDetailBack')) {
    var dBack = document.createElement('div');
    dBack.id = 'pcDetailBack';
    dBack.className = 'pcDetailBack';
    dBack.textContent = '‹ 返回';
    dBack.title = '返回 (Esc)';
    detail.insertBefore(dBack, detail.firstChild);
    on(dBack, 'click', function () { detail.classList.remove('show', 'in'); });
  }

  /* ---------- 快捷键说明 ---------- */
  var helpMask = document.createElement('div');
  helpMask.id = 'pcHelpMask';
  helpMask.className = 'pcHelpMask';
  helpMask.innerHTML =
    '<div class="pcHelpCard">' +
      '<div class="pcHelpHd"><b>鼠标与键盘操作</b><span class="pcHelpClose" id="pcHelpClose">✕</span></div>' +
      '<div class="pcHelpCols">' +
        '<div class="pcHelpGroup"><h3>日常浏览</h3>' +
          '<div class="pcHelpRow"><span>返回上一级 / 关闭弹层</span><kbd>Esc / 鼠标侧后退键</kbd></div>' +
          '<div class="pcHelpRow"><span>聚焦影片搜索框</span><kbd>Ctrl+K 或 /</kbd></div>' +
          '<div class="pcHelpRow"><span>快捷键说明</span><kbd>? 或 F1</kbd></div>' +
          '<div class="pcHelpRow"><span>窗口全屏切换</span><kbd>F11</kbd></div>' +
        '</div>' +
        '<div class="pcHelpGroup"><h3>正片播放</h3>' +
          '<div class="pcHelpRow"><span>播放 / 暂停</span><kbd>单击画面 / K</kbd></div>' +
          '<div class="pcHelpRow"><span>二倍速快进（按住加速，松开恢复）</span><kbd>长按空格</kbd></div>' +
          '<div class="pcHelpRow"><span>全屏播放切换</span><kbd>双击画面 / F / F11</kbd></div>' +
          '<div class="pcHelpRow"><span>快退 / 快进 5 秒（Shift 为 30 秒）</span><kbd>← / →</kbd></div>' +
          '<div class="pcHelpRow"><span>音量调节</span><kbd>↑ / ↓ 或滚轮</kbd></div>' +
          '<div class="pcHelpRow"><span>静音</span><kbd>M</kbd></div>' +
          '<div class="pcHelpRow"><span>上一集 / 下一集</span><kbd>P / N</kbd></div>' +
          '<div class="pcHelpRow"><span>打开 / 关闭右侧选集</span><kbd>C</kbd></div>' +
          '<div class="pcHelpRow"><span>更换线路 / 画面比例菜单</span><kbd>L / R</kbd></div>' +
          '<div class="pcHelpRow"><span>声音封顶与增益菜单</span><kbd>A</kbd></div>' +
        '</div>' +
        '<div class="pcHelpGroup"><h3>短剧</h3>' +
          '<div class="pcHelpRow"><span>下一部 / 上一部</span><kbd>滚轮 或 ↓ / ↑</kbd></div>' +
          '<div class="pcHelpRow"><span>播放 / 暂停</span><kbd>单击画面 / 空格</kbd></div>' +
          '<div class="pcHelpRow"><span>静音</span><kbd>M</kbd></div>' +
        '</div>' +
      '</div>' +
      '<div class="pcHelpTip">播放源解析、断点续播、失败重试与自动换线、自动下一集、历史与收藏均沿用原页面逻辑。播放中按 Esc 先退出全屏，再按一次返回详情。</div>' +
    '</div>';
  document.body.appendChild(helpMask);
  function toggleHelp(force) {
    var show = typeof force === 'boolean' ? force : !helpMask.classList.contains('on');
    helpMask.classList.toggle('on', show);
  }
  on(q('pcHelpClose'), 'click', function () { toggleHelp(false); });
  on(helpMask, 'click', function (e) { if (e.target === helpMask) toggleHelp(false); });

  /* ---------- 播放器鼠标与键盘增强 ---------- */
  var pv = q('pv'), taps = q('pTaps'), vid = q('vid');
  if (pv && taps && vid) {
    q('bPrev') && (q('bPrev').title = '上一集 (P)');
    q('bNext') && (q('bNext').title = '下一集 (N)');
    q('bPlay') && (q('bPlay').title = '播放 / 暂停 (空格)');
    q('bRate') && (q('bRate').title = '切换倍速');
    q('bEps') && (q('bEps').title = '选集 (C)');
    q('bBack') && (q('bBack').title = '返回 (Esc)');
    q('pBack') && (q('pBack').title = '返回详情 (Esc)');

    /* 音量控件放在底部右侧，直接操作同一个 video 元素 */
    var pbtns = q('pbtns');
    var bRate = q('bRate');
    var volBox = document.createElement('div');
    volBox.className = 'pcVolCtl';
    volBox.innerHTML = '<div class="pbtn" id="pcMute" title="静音 (M)">音量</div><input class="pcVolRange" id="pcVol" type="range" min="0" max="1" step="0.05" value="1" title="音量 (↑/↓)">';
    if (pbtns && bRate) pbtns.insertBefore(volBox, bRate);
    else if (pbtns) pbtns.appendChild(volBox);

    var fsBtn = document.createElement('div');
    fsBtn.id = 'bPcFs';
    fsBtn.className = 'pbtn';
    fsBtn.textContent = '全屏';
    fsBtn.title = '进入全屏 (F)';
    if (pbtns) pbtns.appendChild(fsBtn);
    on(fsBtn, 'click', function (e) { e.stopPropagation(); window.__kxPcSetFs(null); showCtlSafe(); });

    function paintVolume() {
      var r = q('pcVol'), m = q('pcMute');
      if (r) r.value = vid.muted ? 0 : vid.volume;
      if (m) m.textContent = (vid.muted || vid.volume === 0) ? '静音' : '音量';
    }
    on(q('pcVol'), 'input', function (e) {
      e.stopPropagation();
      try { vid.volume = Math.max(0, Math.min(1, parseFloat(this.value))); vid.muted = vid.volume === 0; } catch (err) {}
      paintVolume();
    });
    on(q('pcVol'), 'change', function (e) { e.stopPropagation(); });
    on(q('pcMute'), 'click', function (e) { e.stopPropagation(); toggleMute(); });
    on(vid, 'volumechange', paintVolume);
    paintVolume();

    function showCtlSafe() { try { if (typeof showCtl === 'function') showCtl(); } catch (e) {} }
    function togglePlay() {
      if (!pv.classList.contains('show')) return;
      try {
        if (vid.paused) vid.play().catch(function () {}); else vid.pause();
        showCtlSafe();
      } catch (e) {}
    }
    function seekBy(sec) {
      if (!pv.classList.contains('show')) return;
      var d = vid.duration || 0;
      if (!(d > 0)) return;
      var t = Math.max(0, Math.min(d, (vid.currentTime || 0) + sec));
      try { vid.currentTime = t; } catch (e) {}
      var fill = q('barFill'), knob = q('barKnob'), cur = q('tCur');
      var pct = t / d * 100;
      if (fill) fill.style.width = pct + '%';
      if (knob) knob.style.left = pct + '%';
      if (cur) cur.textContent = fmtLocal(t);
      try { tip((sec >= 0 ? '快进 ' : '快退 ') + Math.abs(sec) + ' 秒 · ' + fmtLocal(t), 950); } catch (e) {}
      showCtlSafe();
    }
    function fmtLocal(t) {
      t = Math.max(0, Math.floor(t || 0));
      var h = Math.floor(t / 3600), m = Math.floor(t % 3600 / 60), s = t % 60;
      var mm = (m < 10 ? '0' : '') + m, ss = (s < 10 ? '0' : '') + s;
      return h > 0 ? h + ':' + mm + ':' + ss : mm + ':' + ss;
    }
    window.__kxPcSeekBy = seekBy;

    /* 鼠标悬停进度条显示时间点 */
    var bar = q('bar');
    var barTip = document.createElement('div');
    barTip.className = 'pcBarTip';
    if (bar) {
      bar.appendChild(barTip);
      on(bar, 'mousemove', function (e) {
        var r = bar.getBoundingClientRect(), d = vid.duration || 0;
        var p = Math.max(0, Math.min(1, (e.clientX - r.left) / r.width));
        barTip.style.display = d > 0 ? 'block' : 'none';
        barTip.style.left = Math.max(24, Math.min(r.width - 24, e.clientX - r.left)) + 'px';
        barTip.textContent = fmtLocal(p * d);
      });
      on(bar, 'mouseleave', function () { barTip.style.display = 'none'; });
      on(bar, 'mousedown', showCtlSafe);
    }

    /* 单击播放/暂停，双击全屏（250ms 内区分，避免单击动作抢在双击前触发） */
    var clickT = 0;
    on(taps, 'click', function (e) {
      if (e.button !== 0) return;
      clearTimeout(clickT);
      clickT = setTimeout(function () { togglePlay(); }, 240);
    });
    on(taps, 'dblclick', function (e) {
      e.preventDefault();
      clearTimeout(clickT);
      window.__kxPcSetFs(null);
    });
    on(pv, 'contextmenu', function (e) { e.preventDefault(); showCtlSafe(); });

    /* 自动播放若被拦，waiting 会把 #spin 盖在 #pTaps 上方；给加载层本身一个恢复播放入口 */
    on(q('spin'), 'click', function (e) {
      e.stopPropagation();
      try { vid.play().catch(function () {}); } catch (err) {}
      showCtlSafe();
    });

    /* 右侧选集打开期间保持控制条可见，关闭后再按原计时器收起 */
    if (typeof window.showCtl === 'function' && !window.__kxPcShowCtlWrapped) {
      var origShowCtlFn = window.showCtl;
      window.__kxPcShowCtlWrapped = true;
    window.showCtl = function () {
      var r = origShowCtlFn.apply(this, arguments);
      try {
        if (((q('epDrawer') && q('epDrawer').classList.contains('on')) || window.__kxPcMenuOpen) && window.S) clearTimeout(S.p.hideT);
      } catch (e) {}
      return r;
    };
  }
  if (typeof window.openEpDrawer === 'function' && !window.__kxPcOpenEpsWrapped) {
    var origOpenEps = window.openEpDrawer;
    window.__kxPcOpenEpsWrapped = true;
    window.openEpDrawer = function () {
      if (window.__kxPcCloseMenus) window.__kxPcCloseMenus();
      var r = origOpenEps.apply(this, arguments);
      try { showCtlSafe(); } catch (e) {}
      return r;
    };
  }

    /* 鼠标移动唤醒控制条，静止后隐藏光标 */
    var idleT = 0;
    on(pv, 'mousemove', function () {
      showCtlSafe();
      pv.classList.remove('idle');
      clearTimeout(idleT);
      idleT = setTimeout(function () {
        if (!vid.paused && !q('epDrawer').classList.contains('on')) pv.classList.add('idle');
      }, 2600);
    }, { passive: true });

    on(pv, 'wheel', function (e) {
      if (!pv.classList.contains('show')) return;
      if (e.target.closest && (e.target.closest('#epDrawer') || e.target.closest('#epMask'))) return;
      if (e.deltaY === 0) return;
      e.preventDefault();
      try {
        var nv = Math.max(0, Math.min(1, (vid.muted ? 0 : vid.volume) + (e.deltaY < 0 ? 0.05 : -0.05)));
        vid.muted = false; vid.volume = nv;
        paintVolume();
        try { tip('音量 ' + Math.round(nv * 100) + '%', 800); } catch (err) {}
        showCtlSafe();
      } catch (err2) {}
    }, { passive: false });

    /* ---------- 右下角「换线」与「比例」按钮 + 上弹菜单 ---------- */
    function escH(t) {
      return String(t == null ? '' : t).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
    }
    var bEpsBtn = q('bEps');
    var lineBtn = document.createElement('div');
    lineBtn.id = 'bPcLine';
    lineBtn.className = 'pbtn';
    lineBtn.textContent = '换线';
    lineBtn.title = '更换线路 (L)';
    var ratioBtn = document.createElement('div');
    ratioBtn.id = 'bPcRatio';
    ratioBtn.className = 'pbtn';
    ratioBtn.textContent = '比例';
    ratioBtn.title = '画面比例 (R)';
    var filterBtn = document.createElement('div');
    filterBtn.id = 'bPcFilter';
    filterBtn.className = 'pbtn';
    filterBtn.textContent = '封顶';
    filterBtn.title = '声音封顶与增益 (A)';
    if (pbtns && bEpsBtn) {
      pbtns.insertBefore(lineBtn, bEpsBtn);
      pbtns.insertBefore(ratioBtn, bEpsBtn);
      pbtns.insertBefore(filterBtn, bEpsBtn);
    } else if (pbtns) {
      pbtns.appendChild(lineBtn);
      pbtns.appendChild(ratioBtn);
      pbtns.appendChild(filterBtn);
    }

    var menuMask = document.createElement('div');
    menuMask.className = 'pcPvMenuMask';
    pv.appendChild(menuMask);

    var lineMenu = document.createElement('div');
    lineMenu.className = 'pcPvMenu pcPvLineMenu';
    lineMenu.innerHTML = '<div class="pcmHd"><b>更换线路</b><span class="pcmRefresh" id="pcmLineRefresh">刷新线路</span></div>' +
      '<div class="pcmList" id="pcmLineList"></div>' +
      '<div class="pcmFt">换线后保持当前集数和播放进度</div>';
    pv.appendChild(lineMenu);

    var ratioMenu = document.createElement('div');
    ratioMenu.className = 'pcPvMenu pcPvRatioMenu';
    ratioMenu.innerHTML = '<div class="pcmHd"><b>画面比例</b></div><div class="pcmList" id="pcmRatioList"></div>';
    pv.appendChild(ratioMenu);

    var filterMenu = document.createElement('div');
    filterMenu.className = 'pcPvMenu pcPvFilterMenu';
    filterMenu.innerHTML =
      '<div class="pcmHd"><b>声音封顶与增益</b><span class="pcmRefresh" id="pcmAfReset">恢复默认</span></div>' +
      '<div class="pcmAfBody">' +
        '<div class="pcmSecT">音量封顶（夜间防炸：只压超过上限的大声）</div>' +
        '<div class="pcmGainGrid pcmCeilGrid" id="pcmCeilGrid"></div>' +
        '<div class="pcmCeilRow"><input type="range" id="pcmCeilRange" min="10" max="100" step="5" value="50"><span id="pcmCeilVal"></span></div>' +
        '<div class="pcmSecT">声音增益（可选，低于上限的原声不受影响）</div>' +
        '<div class="pcmGainGrid" id="pcmAfGains"></div>' +
      '</div>' +
      '<div class="pcmFt" id="pcmAfFt"></div>';
    pv.appendChild(filterMenu);

    var RATIOS = [
      { k: 'contain', name: '适应屏幕', desc: '保持原比例完整显示' },
      { k: '16:9', name: '16:9', desc: '标准宽屏比例' },
      { k: '4:3', name: '4:3', desc: '经典方屏比例' },
      { k: 'fill', name: '拉伸铺满', desc: '拉伸铺满整个窗口' }
    ];
    function curRatio() {
      return (window.S && S.p && S.p.ratio) || 'contain';
    }
    function ratioName(k) {
      for (var i = 0; i < RATIOS.length; i++) if (RATIOS[i].k === k) return RATIOS[i].name;
      return '适应屏幕';
    }

    function closePvMenus(silent) {
      var wasOpen = lineMenu.classList.contains('on') || ratioMenu.classList.contains('on') || filterMenu.classList.contains('on');
      lineMenu.classList.remove('on');
      ratioMenu.classList.remove('on');
      filterMenu.classList.remove('on');
      menuMask.classList.remove('on');
      lineBtn.classList.remove('on');
      ratioBtn.classList.remove('on');
      filterBtn.classList.remove('on');
      window.__kxPcMenuOpen = false;
      if (wasOpen && !silent) showCtlSafe();
      return wasOpen;
    }
    window.__kxPcCloseMenus = closePvMenus;

    function placeMenu(menu, btn) {
      var br = btn.getBoundingClientRect(), pr = pv.getBoundingClientRect();
      menu.style.left = '0px'; menu.style.top = '0px';
      var mw = menu.offsetWidth || 280, mh = menu.offsetHeight || 200;
      var left = br.right - pr.left - mw;
      if (left + mw > pr.width - 16) left = pr.width - mw - 16;
      if (left < 16) left = 16;
      var top = br.top - pr.top - mh - 12;
      if (top < 16) top = 16;
      if (top + mh > pr.height - 16) top = Math.max(16, pr.height - mh - 16);
      menu.style.left = Math.round(left) + 'px';
      menu.style.top = Math.round(top) + 'px';
    }

    function paintBtns() {
      var curLine = (window.S && S.p && S.p.lineName) ? S.p.lineName : '';
      if (!curLine && window.S && S.p && S.p.vod && Array.isArray(S.p.vod.lines) && S.p.vod.lines[S.p.line || 0]) {
        curLine = S.p.vod.lines[S.p.line || 0].from || '';
      }
      lineBtn.title = '更换线路 (L)' + (curLine ? '：当前 ' + curLine : '');
      /* 菜单开着时若当前线路变了（自动换线/脚本换线），同步红标高亮 */
      if (lineMenu.classList.contains('on') && window.S && S.p) {
        var stNow = S.p.line || 0;
        var itemsNow = q('pcmLineList').querySelectorAll('.pcmItem');
        for (var k = 0; k < itemsNow.length; k++) {
          var isC = (+itemsNow[k].getAttribute('data-li')) === stNow;
          itemsNow[k].classList.toggle('cur', isC);
          var tag = itemsNow[k].querySelector('.pcmCurTag');
          if (isC && !tag) {
            var sp = document.createElement('span'); sp.className = 'pcmCurTag'; sp.textContent = '当前';
            itemsNow[k].insertBefore(sp, itemsNow[k].lastElementChild);
          } else if (!isC && tag) tag.parentNode.removeChild(tag);
        }
      }
      var rk = curRatio();
      ratioBtn.title = '画面比例 (R)：当前 ' + ratioName(rk);
      ratioBtn.classList.toggle('alt', rk !== 'contain');
      paintAfBtn();
    }

    function renderLineItems(loadingText) {
      var list = q('pcmLineList');
      if (!list) return;
      var st = window.S && S.p ? (S.p.line || 0) : 0;
      var v = window.S && S.p ? S.p.vod : null;
      if (loadingText) {
        list.innerHTML = '<div class="pcmLoading">' + escH(loadingText) + '</div>';
        return;
      }
      var lines = (v && Array.isArray(v.lines)) ? v.lines : [];
      if (!lines.length) {
        list.innerHTML = '<div class="pcmLoading">没拿到线路列表，点右上角「刷新线路」重试</div>';
        paintBtns();
        return;
      }
      var h = '';
      for (var i = 0; i < lines.length; i++) {
        var l = lines[i] || {};
        var nm = l.from || l.name || ('线路' + (i + 1));
        var isCur = i === st;
        h += '<div class="pcmItem' + (isCur ? ' cur' : '') + '" data-li="' + i + '">' +
          '<span class="pcmDot"></span>' +
          '<span class="pcmName" title="' + escH(nm) + '">' + escH(nm) + '</span>' +
          (isCur ? '<span class="pcmCurTag">当前</span>' : '') +
          '<span class="pcmMeta">' + (l.n ? escH(l.n) + ' 集' : '') + '</span>' +
          '</div>';
      }
      var keepTop = list.scrollTop || 0;
      list.innerHTML = h;
      list.scrollTop = keepTop;
      paintBtns();
    }

    function setLineFt(j, done) {
      var ft = lineMenu.querySelector('.pcmFt');
      if (!ft) return;
      var n = (window.S && S.p && S.p.vod && Array.isArray(S.p.vod.lines)) ? S.p.vod.lines.length : 0;
      if (done) ft.textContent = '共 ' + n + ' 条线路 · 换线后保持当前集数和进度';
      else ft.textContent = '全网线路持续增加中：已找到 ' + n + ' 条（已查 ' + (j.doneSrc || 0) + '/' + (j.srcTotal || '?') + ' 个源）…';
    }

    function streamMenuLines(force) {
      if (typeof window.streamPlayLines !== 'function') {
        getPlayLines(function () { if (lineMenu.classList.contains('on')) renderLineItems(); });
        return;
      }
      window.streamPlayLines(force, function (j, done) {
        if (!lineMenu.classList.contains('on')) return;
        renderLineItems();
        setLineFt(j, done);
        placeMenu(lineMenu, lineBtn);
        showCtlSafe();
      });
    }

    function openLineMenu() {
      var opening = !lineMenu.classList.contains('on');
      closePvMenus(true);
      if (!opening) { closePvMenus(); return; }
      if (q('epDrawer') && q('epDrawer').classList.contains('on') && window.closeEpDrawer) window.closeEpDrawer();
      renderLineItems();
      var ft = lineMenu.querySelector('.pcmFt');
      if (ft) ft.textContent = '正在实时搜集全网线路，来一个显示一个…';
      lineMenu.classList.add('on');
      menuMask.classList.add('on');
      lineBtn.classList.add('on');
      window.__kxPcMenuOpen = true;
      showCtlSafe();
      placeMenu(lineMenu, lineBtn);
      streamMenuLines(false);
    }

    function renderRatioItems() {
      var list = q('pcmRatioList');
      if (!list) return;
      var cur = curRatio(), h = '';
      for (var i = 0; i < RATIOS.length; i++) {
        var r = RATIOS[i];
        h += '<div class="pcmItem pcmRatioItem' + (r.k === cur ? ' cur' : '') + '" data-r="' + r.k + '">' +
          '<div class="pcmRTxt"><b>' + escH(r.name) + '</b><small>' + escH(r.desc) + '</small></div>' +
          '<span class="pcmCheck">' + (r.k === cur ? '✓' : '') + '</span>' +
          '</div>';
      }
      list.innerHTML = h;
      paintBtns();
    }

    function openRatioMenu() {
      var opening = !ratioMenu.classList.contains('on');
      closePvMenus(true);
      if (!opening) { closePvMenus(); return; }
      if (q('epDrawer') && q('epDrawer').classList.contains('on') && window.closeEpDrawer) window.closeEpDrawer();
      ratioMenu.classList.add('on');
      menuMask.classList.add('on');
      ratioBtn.classList.add('on');
      window.__kxPcMenuOpen = true;
      renderRatioItems();
      showCtlSafe();
      placeMenu(ratioMenu, ratioBtn);
    }

    on(lineBtn, 'click', function (e) { e.stopPropagation(); openLineMenu(); });
    on(ratioBtn, 'click', function (e) { e.stopPropagation(); openRatioMenu(); });
    on(menuMask, 'click', function (e) { e.stopPropagation(); closePvMenus(); });
    on(lineMenu, 'click', function (e) { e.stopPropagation(); });
    on(ratioMenu, 'click', function (e) { e.stopPropagation(); });
    on(lineMenu, 'mousedown', function (e) { e.stopPropagation(); });
    on(ratioMenu, 'mousedown', function (e) { e.stopPropagation(); });

    on(q('pcmLineList'), 'click', function (e) {
      var item = e.target.closest('.pcmItem');
      if (!item) return;
      var li = +item.getAttribute('data-li');
      if (typeof window.manualSwitchLine !== 'function') { closePvMenus(); return; }
      closePvMenus(true);
      window.manualSwitchLine(li, function () { paintBtns(); showCtlSafe(); });
      showCtlSafe();
    });
    on(q('pcmLineRefresh'), 'click', function (e) {
      e.stopPropagation();
      if (!window.S || !S.p.vod) return;
      if (S.p.vod.__ls && typeof window.streamPlayLines === 'function') {
        /* 强制重开一条流，清空已有 __ls.done 后实时更新 */
        streamMenuLines(true);
        setLineFt({}, false);
      } else if (typeof window.fetchPlayLines === 'function') {
        renderLineItems('正在刷新线路表…');
        fetchPlayLines(S.p.vod, function () {
          if (lineMenu.classList.contains('on')) { renderLineItems(); placeMenu(lineMenu, lineBtn); }
        });
      }
    });
    on(q('pcmRatioList'), 'click', function (e) {
      var item = e.target.closest('.pcmRatioItem');
      if (!item) return;
      var mode = item.getAttribute('data-r');
      if (typeof window.applyVidRatio === 'function') window.applyVidRatio(mode);
      renderRatioItems();
      try { tip('画面比例：' + ratioName(mode), 1100); } catch (err) {}
      showCtlSafe();
    });

    /* ---------- 音量封顶（夜间防炸）与声音增益（可选） ---------- */
    var CEIL_PRESETS = [
      { v: 0, label: '关闭' }, { v: 0.2, label: '20%' }, { v: 0.3, label: '30%' }, { v: 0.4, label: '40%' },
      { v: 0.5, label: '50%' }, { v: 0.6, label: '60%' }, { v: 0.7, label: '70%' }, { v: 0.85, label: '85%' }
    ];
    var AF_GAINS = [
      { v: 1, top: '1.0×', sub: '原声' },
      { v: 1.2, top: '1.2×', sub: '+1.6dB' },
      { v: 1.5, top: '1.5×', sub: '+3.5dB' },
      { v: 2, top: '2.0×', sub: '+6dB' },
      { v: 2.5, top: '2.5×', sub: '+8dB' },
      { v: 3, top: '3.0×', sub: '+9.5dB' }
    ];
    function lsGet(k, def) { try { var v = localStorage.getItem(k); return v === null ? def : v; } catch (e) { return def; } }
    function lsSet(k, v) { try { localStorage.setItem(k, String(v)); } catch (e) {} }
    function validGain(g) { g = parseFloat(g); return (isFinite(g) && g >= 0.5 && g <= 4) ? g : 1; }
    function validCeil(c) { c = parseFloat(c); return (isFinite(c) && c >= 0.05 && c <= 1) ? c : 0; }
    var lastCeil = validCeil(lsGet('kx_vol_lastceil', '0.5')) || 0.5;
    var afState = { ceil: validCeil(lsGet('kx_vol_ceil', '0')), gain: validGain(lsGet('kx_vol_gain', '1')) };
    // 清理旧滤波版本留下的记忆，避免旧增益残留
    try { localStorage.setItem('kx_af_mode', 'off'); localStorage.setItem('kx_af_gain', '1'); } catch (eOld) {}
    if (afState.ceil > 0) lastCeil = afState.ceil;
    var eng = null, engIniting = false, engInitQ = [];

    // 纯音量封顶限幅器（AudioWorklet，实时音频线程）：
    // 5ms 前瞻窗口内只看最大峰值，低于上限 reqG=1（原样不动、绝不抬小声），超过才压；1.5ms 平滑压下、150ms 缓慢恢复。
    // 纯静态封顶曲线：无包络、无起音/恢复、无增益随时间变化 -> 从原理上不可能产生“呜呜呜”丧尸音（人声不会被低音/爆炸抽吸压小）。
    // 上限 ceil 的 72% 以下严格 y=x 线性直通；超过部分用 tanh 平滑弯向渐近线 ceil，数学上 |y| < ceil 永不超上限。
    function makeCeilCurve(ceil) {
      var N = 32768, c = new Float32Array(N);
      var knee = ceil * 0.72, span = Math.max(0.004, ceil - knee);
      for (var i = 0; i < N; i++) {
        var x = i / (N - 1) * 2 - 1, ax = Math.abs(x), y;
        if (ax <= knee) y = x;
        else y = (x < 0 ? -1 : 1) * (knee + span * Math.tanh((ax - knee) / span));
        c[i] = y;
      }
      return c;
    }

    function ensureAudioEngine(cb) {
      if (eng) {
        if (eng.ctx.state === "suspended") eng.ctx.resume().catch(function () {});
        if (cb) cb(eng);
        return eng;
      }
      if (engIniting) { if (cb) engInitQ.push(cb); return null; }
      engIniting = true;
      var AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) { engIniting = false; if (cb) cb(null); return null; }
      var ctx;
      // latencyHint:"playback" 使用媒体播放级大缓冲，避免蓝牙音箱/A2DP 下小缓冲欠载引起的爆音与断续怪声
      try { ctx = new AC({ latencyHint: "playback" }); } catch (e0) { try { ctx = new AC(); } catch (e1) { engIniting = false; if (cb) cb(null); return null; } }
      var src, masterGain, shaper, volGain, ana;
      try {
        src = ctx.createMediaElementSource(vid);
        masterGain = ctx.createGain(); masterGain.gain.value = afState.gain;
        shaper = ctx.createWaveShaper(); shaper.oversample = "2x";
        volGain = ctx.createGain(); volGain.gain.value = vid.muted ? 0 : vid.volume;
        ana = ctx.createAnalyser(); ana.fftSize = 2048;
        volGain.connect(ctx.destination); volGain.connect(ana);
      } catch (errG) {
        engIniting = false;
        try { ctx.close(); } catch (eC) {}
        if (cb) cb(null);
        return null;
      }
      eng = { ctx: ctx, src: src, masterGain: masterGain, shaper: shaper, volGain: volGain, ana: ana, wiredMode: "" };
      engIniting = false;
      if (ctx.state === "suspended") ctx.resume().catch(function () {});
      on(vid, "volumechange", function () {
        if (!eng) return;
        var target = vid.muted ? 0 : (vid.volume || 0);
        try { eng.volGain.gain.setTargetAtTime(target, eng.ctx.currentTime, 0.01); } catch (e) {}
      });
      setInterval(function () {
        if (!eng) return;
        var target = vid.muted ? 0 : (vid.volume || 0);
        if (Math.abs(eng.volGain.gain.value - target) > 0.004) {
          try { eng.volGain.gain.setTargetAtTime(target, eng.ctx.currentTime, 0.01); } catch (e) {}
        }
      }, 250);
      on(vid, "play", function () {
        if (eng && eng.ctx.state === "suspended") eng.ctx.resume().catch(function () {});
      });
      applyAf(true);
      if (cb) {
        try { cb(eng); } catch (eCb) {}
        for (var i = 0; i < engInitQ.length; i++) { try { engInitQ[i](eng); } catch (eI) {} }
        engInitQ = [];
      }
      return eng;
    }

    function applyAf(fromInit) {
      lsSet("kx_vol_ceil", String(afState.ceil));
      lsSet("kx_vol_gain", String(afState.gain));
      if (afState.ceil > 0) { lastCeil = afState.ceil; lsSet("kx_vol_lastceil", String(afState.ceil)); }
      var isNative = afState.ceil <= 0 && Math.abs(afState.gain - 1) < 0.001;
      if (!eng) {
        if (isNative) { paintAfBtn(); return true; } // 从未开过音效：完全不创建 AudioContext，纯原生通路
        // 已经开过音效：退回到纯导线（无压缩/无限幅/无波形整形，线性 1:1）
      }
      var e = eng, now = e.ctx.currentTime;
      var mode = afState.ceil > 0 ? "ceil" : (isNative ? "wire" : "gain");
      try { e.src.disconnect(); } catch (d1) {}
      try { e.masterGain.disconnect(); } catch (d2) {}
      try { e.shaper.disconnect(); } catch (d3) {}
      if (mode === "wire") {
        e.masterGain.gain.value = 1;
        e.src.connect(e.volGain);
      } else if (mode === "ceil") {
        e.shaper.curve = makeCeilCurve(afState.ceil);
        e.masterGain.gain.setTargetAtTime(afState.gain, now, 0.015);
        e.src.connect(e.masterGain); e.masterGain.connect(e.shaper); e.shaper.connect(e.volGain);
      } else {
        e.shaper.curve = makeCeilCurve(0.96);
        e.masterGain.gain.setTargetAtTime(afState.gain, now, 0.015);
        e.src.connect(e.masterGain); e.masterGain.connect(e.shaper); e.shaper.connect(e.volGain);
      }
      e.wiredMode = mode;
      if (e.ctx.state === "suspended") e.ctx.resume().catch(function () {});
      paintAfBtn();
      return true;
    }

    function paintAfBtn() {
      if (!filterBtn) return;
      var hasCeil = afState.ceil > 0, hasGain = Math.abs(afState.gain - 1) > 0.001;
      var active = hasCeil || hasGain;
      filterBtn.classList.toggle('alt', active);
      filterBtn.textContent = hasCeil ? ('封顶' + Math.round(afState.ceil * 100) + '%') : (hasGain ? ('增益' + afState.gain + '×') : '封顶');
      var ct = hasCeil ? ('上限 ' + Math.round(afState.ceil * 100) + '%') : '未封顶';
      filterBtn.title = '声音封顶与增益 (A)：' + ct + '，增益 ' + afState.gain + '×';
      var ft = q('pcmAfFt');
      if (ft) ft.textContent = active ? ('当前：' + ct + ' · 增益 ' + afState.gain + '×') : '当前：原声直通 · 未封顶 · 增益 1.0×';
    }

    function renderAfMenu() {
      var ch = '';
      for (var i = 0; i < CEIL_PRESETS.length; i++) {
        var c = CEIL_PRESETS[i], cc = Math.abs(c.v - afState.ceil) < 0.001;
        ch += '<div class="pcmGainOpt' + (cc ? ' cur' : '') + '" data-ceil="' + c.v + '">' + c.label + '<small>' + (c.v === 0 ? '不限制' : '最大音量') + '</small></div>';
      }
      q('pcmCeilGrid').innerHTML = ch;
      var rg = q('pcmCeilRange'), rv = q('pcmCeilVal');
      var showV = Math.round((afState.ceil > 0 ? afState.ceil : lastCeil) * 100);
      if (rg) rg.value = String(showV);
      if (rv) rv.textContent = afState.ceil > 0 ? ('当前上限：' + Math.round(afState.ceil * 100) + '%') : ('当前未封顶（拖动滑块即开启）');
      var gh = '';
      for (var j = 0; j < AF_GAINS.length; j++) {
        var g = AF_GAINS[j], gc = Math.abs(g.v - afState.gain) < 0.001;
        gh += '<div class="pcmGainOpt' + (gc ? ' cur' : '') + '" data-afg="' + g.v + '">' + g.top + '<small>' + g.sub + '</small></div>';
      }
      q('pcmAfGains').innerHTML = gh;
      paintAfBtn();
    }

    function openFilterMenu() {
      var opening = !filterMenu.classList.contains('on');
      closePvMenus(true);
      if (!opening) { closePvMenus(); return; }
      if (q('epDrawer') && q('epDrawer').classList.contains('on') && window.closeEpDrawer) window.closeEpDrawer();
      filterMenu.classList.add('on');
      menuMask.classList.add('on');
      filterBtn.classList.add('on');
      window.__kxPcMenuOpen = true;
      renderAfMenu();
      showCtlSafe();
      placeMenu(filterMenu, filterBtn);
    }

    on(filterBtn, 'click', function (e) { e.stopPropagation(); openFilterMenu(); });
    on(filterMenu, 'click', function (e) { e.stopPropagation(); });
    on(filterMenu, 'mousedown', function (e) { e.stopPropagation(); });
    on(q('pcmCeilGrid'), 'click', function (e) {
      var item = e.target.closest('[data-ceil]');
      if (!item) return;
      afState.ceil = validCeil(item.getAttribute('data-ceil'));
      applyAf();
      renderAfMenu();
      try { tip(afState.ceil > 0 ? ('音量封顶：最大 ' + Math.round(afState.ceil * 100) + '%') : '已关闭音量封顶', 1300); } catch (err) {}
      showCtlSafe();
    });
    on(q('pcmCeilRange'), 'input', function (e) {
      var v = parseInt(e.target.value, 10);
      if (!isFinite(v)) return;
      if (v < 10) v = 10; if (v > 100) v = 100;
      afState.ceil = v / 100;
      applyAf();
      renderAfMenu();
    });
    on(q('pcmCeilRange'), 'change', function () {
      try { tip('音量封顶：最大 ' + Math.round(afState.ceil * 100) + '%', 1200); } catch (err) {}
    });
    on(q('pcmAfGains'), 'click', function (e) {
      var item = e.target.closest('[data-afg]');
      if (!item) return;
      afState.gain = validGain(item.getAttribute('data-afg'));
      applyAf();
      renderAfMenu();
      try { tip('声音增益：' + afState.gain + '×', 1200); } catch (err) {}
      showCtlSafe();
    });
    on(q('pcmAfReset'), 'click', function (e) {
      e.stopPropagation();
      afState.ceil = 0; afState.gain = 1;
      applyAf();
      renderAfMenu();
      try { tip('已恢复：关闭封顶 · 原声增益', 1400); } catch (err) {}
      showCtlSafe();
    });

    window.__kxPcAudio = {
      getState: function () {
        return { ceil: afState.ceil, gain: afState.gain, created: !!eng, ctxState: eng ? eng.ctx.state : null,
                 sampleRate: eng ? eng.ctx.sampleRate : 0, isWorklet: eng ? !!eng.limWrap.isWorklet : false };
      },
      setCeil: function (c) { afState.ceil = validCeil(c); return applyAf(); },
      setGain: function (g) { afState.gain = validGain(g); return applyAf(); },
      peak: function () {
        if (!eng) return -1;
        var buf = new Float32Array(eng.ana.fftSize);
        eng.ana.getFloatTimeDomainData(buf);
        var m = 0; for (var i = 0; i < buf.length; i++) { var a = Math.abs(buf[i]); if (a > m) m = a; }
        return m;
      },
      rms: function () {
        if (!eng) return -1;
        var buf = new Float32Array(eng.ana.fftSize);
        eng.ana.getFloatTimeDomainData(buf);
        var s = 0; for (var i = 0; i < buf.length; i++) s += buf[i] * buf[i];
        return Math.sqrt(s / buf.length);
      },
      node: function () { return eng; }
    };
    window.__kxPcRatioCtl = { apply: function (m) { if (typeof window.applyVidRatio === 'function') window.applyVidRatio(m); paintBtns(); }, open: openRatioMenu, openLine: openLineMenu };
    window.__kxPcMenus = { openLine: openLineMenu, openRatio: openRatioMenu, openFilter: openFilterMenu, close: closePvMenus, lineBtn: lineBtn, ratioBtn: ratioBtn, filterBtn: filterBtn };

    if (typeof window.exitPlay === 'function' && !window.exitPlay.__pcMenuWrapped) {
      var origExitForMenu = window.exitPlay;
      window.exitPlay = function () { closePvMenus(true); return origExitForMenu.apply(this, arguments); };
      window.exitPlay.__pcMenuWrapped = true;
    }
    paintBtns();
  }

  function toggleMute() {
    var v = q('pv').classList.contains('show') ? vid : q('shVid');
    if (!v) return;
    try { v.muted = !v.muted; } catch (e) {}
    var d = q('pv').classList.contains('show') ? (v.muted ? '已静音' : '取消静音') : (v.muted ? '已静音' : '取消静音');
    try { window.pcToast(d, 900); } catch (e2) {}
  }

  /* ---------- 短剧桌面观看：居中竖屏 + 右侧切换按钮 + 滚轮换部 ---------- */
  var shv = q('shv'), shVid = q('shVid');
  if (shv && shVid && !document.querySelector('.pcShNav')) {
    var nav = document.createElement('div');
    nav.className = 'pcShNav';
    nav.innerHTML = '<button type="button" data-sd="1">下一集 ↓</button><button type="button" data-sd="-1">上一集 ↑</button>';
    shv.appendChild(nav);
    on(nav, 'click', function (e) {
      e.stopPropagation();
      var b = e.target.closest('[data-sd]');
      if (b && typeof window.shStep === 'function') window.shStep(+b.getAttribute('data-sd'));
    });
    on(shVid, 'click', function (e) {
      e.stopPropagation();
      try { if (shVid.paused) shVid.play().catch(function () {}); else shVid.pause(); } catch (e2) {}
    });
    var wheelLock = 0;
    on(shv, 'wheel', function (e) {
      if (!shv.classList.contains('on')) return;
      if (e.target.closest && e.target.closest('#shProg')) return;
      e.preventDefault();
      var now = Date.now();
      if (now - wheelLock < 420 || Math.abs(e.deltaY) < 4) return;
      wheelLock = now;
      if (typeof window.shStep === 'function') window.shStep(e.deltaY > 0 ? 1 : -1);
    }, { passive: false });
    /* 提示文案统一走 shHintShow（PC 版单独一句），别再直接改 textContent —— 会被下一帧覆盖 */
  }

  /* 短剧提示原本依赖 touch，也同步显示滚轮提示 */
  var origShHintShow = window.shHintShow;
  if (typeof origShHintShow === 'function' && !origShHintShow.__pcWrapped) {
    window.shHintShow = function (show, text) {
      return origShHintShow(show, text || '滚轮 / \u2191\u2193 切换下一集，C 打开选集');
    };
    window.shHintShow.__pcWrapped = true;
  }

  /* ---------- 横向推荐条支持普通鼠标滚轮横滚 ---------- */
  on(document, 'wheel', function (e) {
    if (e.ctrlKey || !e.target.closest) return;
    var row = e.target.closest('.recRow');
    if (!row || row.scrollWidth <= row.clientWidth) return;
    var d = Math.abs(e.deltaY) >= Math.abs(e.deltaX) ? e.deltaY : e.deltaX;
    var next = row.scrollLeft + d;
    if ((d > 0 && row.scrollLeft + row.clientWidth < row.scrollWidth - 2) ||
        (d < 0 && row.scrollLeft > 2)) {
      e.preventDefault();
      row.scrollLeft = next;
    }
  }, { passive: false, capture: true });

  /* 海报、选集、线路键盘可达（动态渲染出来的也能用） */
  function markFocusable(root) {
    var scope = root && root.querySelectorAll ? root : document;
    var list = scope.querySelectorAll('.card:not([tabindex]), .lchip:not([tabindex]), .ep:not([tabindex])');
    for (var i = 0; i < list.length; i++) list[i].setAttribute('tabindex', '0');
  }
  markFocusable(document);
  if (window.MutationObserver) {
    var mo = new MutationObserver(function (recs) {
      for (var i = 0; i < recs.length; i++) {
        if (recs[i].addedNodes && recs[i].addedNodes.length) { markFocusable(document); return; }
      }
    });
    mo.observe(document.body, { childList: true, subtree: true });
  }

  /* ---------- 返回与键盘总控 ---------- */
  function inTextInput(el) {
    if (!el) return false;
    var tag = el.tagName;
    return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || el.isContentEditable;
  }
  function dlnaOpen() {
    var d = q('dlnaV');
    return d && getComputedStyle(d).display !== 'none';
  }
  function doBack() {
    if (helpMask.classList.contains('on')) { toggleHelp(false); return true; }
    if (window.__kxPcCloseMenus && window.__kxPcCloseMenus()) return true;
    if (dlnaOpen()) { clickId('dlnaClose'); return true; }
    var drop = q('sdrop');
    if (drop && drop.classList.contains('show')) { drop.classList.remove('show'); return true; }
    if (typeof window.__back === 'function') {
      try { return !!window.__back(); } catch (e) {}
    }
    return false;
  }
  window.__kxPcBack = doBack;

  function focusMovieSearch() {
    var s = q('sinput'), sr = q('searchRow');
    if (!s) return;
    if (sr && getComputedStyle(sr).display === 'none') {
      var home = document.querySelector('#tab .tb[data-t="home"]');
      if (home) home.click();
    }
    setTimeout(function () { try { s.focus(); s.select(); } catch (e) {} }, 60);
  }

  /* 长按空格二倍速：按下立即加速到 2x，松开/失焦/退出播放恢复原倍速（不再切暂停） */
  var holdSpace = false, preHoldRate = 1, preHoldLabel = '';
  function activeMainVideo() {
    return (pv && pv.classList.contains('show')) ? vid : null;
  }
  function restoreSpaceRate() {
    if (!holdSpace) return;
    holdSpace = false;
    var v = activeMainVideo() || vid;
    if (v) { try { v.playbackRate = preHoldRate || 1; } catch (e) {} }
    var lbl = document.querySelector('#bRate .lbl');
    if (lbl && preHoldLabel) lbl.textContent = preHoldLabel;
  }
  function startSpaceRate() {
    var v = activeMainVideo();
    if (!v) return false;
    if (holdSpace) return true;
    holdSpace = true;
    preHoldRate = v.playbackRate || 1;
    var lbl = document.querySelector('#bRate .lbl');
    preHoldLabel = lbl ? lbl.textContent : '';
    try { v.playbackRate = 2; } catch (e) {}
    if (lbl) lbl.textContent = '2.0×';
    try { tip('2 倍速快进中（松开空格恢复）', 1100); } catch (e2) {}
    return true;
  }
  window.__kxPcHoldSpace = { start: startSpaceRate, end: restoreSpaceRate, active: function () { return holdSpace; } };
  on(window, 'keyup', function (e) {
    if (e.code === 'Space' || e.key === ' ') { restoreSpaceRate(); }
  }, true);
  on(window, 'blur', restoreSpaceRate, true);
  document.addEventListener('visibilitychange', function () { if (document.hidden) restoreSpaceRate(); }, true);
  if (typeof window.exitPlay === 'function' && !window.exitPlay.__pcHoldWrapped) {
    var origExitForHold = window.exitPlay;
    window.exitPlay = function () { restoreSpaceRate(); return origExitForHold.apply(this, arguments); };
    window.exitPlay.__pcHoldWrapped = true;
  }

  on(window, 'keydown', function (e) {
    if (e.key === 'F11') {
      e.preventDefault(); e.stopPropagation();
      window.__kxPcSetFs(null);
      return;
    }
    if (e.key === 'F1') { e.preventDefault(); toggleHelp(); return; }
    if (e.key === 'Escape') {
      e.preventDefault();
      if (dlnaModal && dlnaModal.classList.contains('on')) { dlnaModal.classList.remove('on'); return; }
      if (window.__kxPcCloseMenus && window.__kxPcCloseMenus()) return;
      if (window.__kxPcState && window.__kxPcState.fs) {
        window.__kxPcSetFs(false);
      } else {
        doBack();
      }
      return;
    }
    if (dlnaOpen()) {
      var dv = q('dlnaVid');
      if (!dv) return;
      switch (e.code) {
        case 'Space': case 'KeyK':
          e.preventDefault(); e.stopPropagation();
          try { if (dv.paused) dv.play().catch(function () {}); else dv.pause(); } catch (err) {}
          break;
        case 'ArrowLeft': case 'ArrowRight':
          e.preventDefault(); e.stopPropagation();
          try { dv.currentTime = Math.max(0, (dv.currentTime || 0) + (e.code === 'ArrowLeft' ? -10 : 10)); } catch (err2) {}
          break;
        case 'ArrowUp': case 'ArrowDown':
          e.preventDefault(); e.stopPropagation();
          try { dv.volume = Math.max(0, Math.min(1, (dv.volume || 0) + (e.code === 'ArrowUp' ? 0.05 : -0.05))); } catch (err3) {}
          break;
        case 'KeyF':
          e.preventDefault();
          try { if (document.fullscreenElement) document.exitFullscreen(); else q('dlnaV').requestFullscreen(); } catch (err4) {}
          break;
        default: break;
      }
      return;
    }
    if (e.key === 'Tab') return;
    if (inTextInput(e.target)) {
      if (e.key === 'Escape') e.target.blur();
      return;
    }
    if (e.ctrlKey && (e.key || '').toLowerCase() === 'k') {
      e.preventDefault(); focusMovieSearch(); return;
    }
    if (e.ctrlKey || e.metaKey || e.altKey) return;

    if (e.key === '?' || (e.code === 'Slash' && e.shiftKey)) { e.preventDefault(); toggleHelp(); return; }
    if (e.key === '/') { e.preventDefault(); focusMovieSearch(); return; }

    var isShort = shv && shv.classList.contains('on');
    var isPlay = pv && pv.classList.contains('show');

    if (isShort) {
      switch (e.code) {
        case 'Space':
          e.preventDefault();
          try { if (shVid.paused) shVid.play().catch(function () {}); else shVid.pause(); } catch (err) {}
          break;
        case 'ArrowDown': case 'PageDown':
          e.preventDefault(); if (typeof window.shStep === 'function') window.shStep(1); break;
        case 'ArrowUp': case 'PageUp':
          e.preventDefault(); if (typeof window.shStep === 'function') window.shStep(-1); break;
        case 'KeyC':
          e.preventDefault();
          if (q('shEpsDrawer').classList.contains('on')) { if (typeof window.shEpsClose === 'function') window.shEpsClose(); }
          else if (typeof window.shEpsOpen === 'function') window.shEpsOpen();
          break;
        case 'KeyM': e.preventDefault(); toggleMute(); break;
        case 'KeyF': e.preventDefault(); window.__kxPcSetFs(null); break;
        case 'Backspace': e.preventDefault(); doBack(); break;
      }
      return;
    }

    if (isPlay) {
      if (e.code === 'Space') {
        e.preventDefault();
        startSpaceRate();
        return;
      }
      switch (e.code) {
        case 'KeyK':
          e.preventDefault(); restoreSpaceRate(); clickId('bPlay'); showCtlSafePublic(); break;
        case 'ArrowLeft':
          e.preventDefault(); window.__kxPcSeekBy && window.__kxPcSeekBy(e.shiftKey ? -30 : -5); break;
        case 'ArrowRight':
          e.preventDefault(); window.__kxPcSeekBy && window.__kxPcSeekBy(e.shiftKey ? 30 : 5); break;
        case 'ArrowUp': case 'ArrowDown':
          e.preventDefault();
          try {
            var step = e.code === 'ArrowUp' ? 0.05 : -0.05;
            vid.volume = Math.max(0, Math.min(1, (vid.muted ? 0 : vid.volume) + step)); vid.muted = false;
          } catch (err) {}
          try { tip('音量 ' + Math.round(vid.volume * 100) + '%', 850); showCtl(); } catch (e2) {}
          break;
        case 'KeyM': e.preventDefault(); toggleMute(); break;
        case 'KeyN': e.preventDefault(); clickId('bNext'); break;
        case 'KeyP': e.preventDefault(); clickId('bPrev'); break;
        case 'KeyC':
          e.preventDefault();
          if (q('epDrawer').classList.contains('on')) closeDrawerSafe();
          else clickId('bEps');
          break;
        case 'KeyL': e.preventDefault(); if (window.__kxPcMenus) window.__kxPcMenus.openLine(); break;
        case 'KeyR': e.preventDefault(); if (window.__kxPcMenus) window.__kxPcMenus.openRatio(); break;
        case 'KeyA': e.preventDefault(); if (window.__kxPcMenus && window.__kxPcMenus.openFilter) window.__kxPcMenus.openFilter(); break;
        case 'KeyF': e.preventDefault(); window.__kxPcSetFs(null); break;
        case 'Backspace': e.preventDefault(); doBack(); break;
      }
      return;
    }

    if (e.code === 'Backspace') { e.preventDefault(); doBack(); return; }
    if ((e.key === 'Enter' || e.code === 'Space') && e.target && e.target.classList) {
      if (e.target.classList.contains('card') || e.target.classList.contains('ep') || e.target.classList.contains('lchip')) {
        e.preventDefault(); e.target.click();
      }
    }
  }, true);

  function closeDrawerSafe() {
    if (typeof window.closeEpDrawer === 'function') window.closeEpDrawer();
  }
  function showCtlSafePublic() {
    try { if (typeof window.showCtl === 'function') window.showCtl(); } catch (e) {}
  }

  /* 鼠标后退侧键（部分触摸板/鼠标映射为 button=3） */
  on(window, 'mousedown', function (e) {
    if (e.button === 3) { e.preventDefault(); e.stopPropagation(); doBack(); }
  }, true);
})();
