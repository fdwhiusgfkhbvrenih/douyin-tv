/*
 * 抖音TV —— 取数引擎注入脚本
 *
 * 跑在 https://www.douyin.com 的页面里，做三件事：
 *   1. 旁听页面的接口响应（尤其 /aweme/v1/web/tab/feed/），回传给原生层
 *   2. 掐死页面里的视频播放 —— 它只负责取数，解码交给 ExoPlayer
 *   3. 提供"补货"入口：让页面自己再滚几次，触发下一批 feed
 *
 * 为什么必须寄生在页面里：a_bogus 签名和 cookie 都绑在 douyin.com 这个
 * origin 上，只有页面自己发的请求才是合法的。这一点没法用别的办法绕。
 */
(function () {
  if (window.__dytv_engine) return;
  window.__dytv_engine = 1;

  var seq = 0;
  var MATCH = /\/aweme\/v1\//;
  var feedHits = 0;

  function log(m) {
    try { DYBridge.log('[JS] ' + m); } catch (e) {}
  }

  function send(url, status, body) {
    if (typeof body !== 'string' || body.length < 40) return;
    try {
      seq++;
      // 单条响应超过 3MB 截断，避免跨进程传输时 OOM
      if (body.length > 3 * 1024 * 1024) body = body.substring(0, 3 * 1024 * 1024);
      DYBridge.onHit(seq, String(url).substring(0, 600), status, body.length, body);
      if (/feed|recommend/.test(url)) {
        feedHits++;
        log('feed 响应 #' + feedHits + '  ' + (body.length >> 10) + 'KB');
      }
    } catch (e) {
      log('回传失败: ' + e);
    }
  }

  // ---------------- fetch hook ----------------
  var origFetch = window.fetch;
  if (origFetch) {
    window.fetch = function () {
      var args = arguments;
      var url = '';
      try {
        var a0 = args[0];
        url = typeof a0 === 'string' ? a0 : (a0 && a0.url) || '';
      } catch (e) {}
      var p = origFetch.apply(this, args);
      if (MATCH.test(url)) {
        try {
          p.then(function (r) {
            try {
              var c = r.clone ? r.clone() : r;
              c.text().then(function (t) { send(url, r.status, t); });
            } catch (e) {}
          });
        } catch (e) {}
      }
      return p;
    };
  }

  // ---------------- XHR hook ----------------
  if (window.XMLHttpRequest) {
    var XO = XMLHttpRequest.prototype.open;
    var XS = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.open = function (m, u) {
      this.__dytv_url = u;
      return XO.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function () {
      var x = this;
      x.addEventListener('load', function () {
        try {
          var u = x.__dytv_url || '';
          if (!MATCH.test(u)) return;
          var t = '';
          try { t = x.responseText; } catch (e) {}
          send(u, x.status, t);
        } catch (e) {}
      });
      return XS.apply(this, arguments);
    };
  }

  log('引擎已注入');

  // ------------------------------------------------------------------
  // 掐死页面自己的视频播放
  //
  // 页面滚起来之后会真的去解码视频，跟 ExoPlayer 抢硬件解码通道。
  // 电视 SoC 通常只有 2~4 个 MediaCodec，被占满就只能软解，直接卡死。
  // ------------------------------------------------------------------
  setInterval(function () {
    try {
      var vs = document.querySelectorAll('video');
      for (var i = 0; i < vs.length; i++) {
        var v = vs[i];
        if (!v.paused) { try { v.pause(); } catch (e) {} }
        if (!v.muted) { try { v.muted = true; } catch (e) {} }
      }
    } catch (e) {}
  }, 700);

  // ------------------------------------------------------------------
  // 切 tab
  // ------------------------------------------------------------------
  window.__dytv_clickTab = function (name) {
    try {
      var best = null, bestTop = 1e9;
      var all = document.querySelectorAll('span, div, a, li, button, p');
      for (var i = 0; i < all.length; i++) {
        var el = all[i];
        if (el.children && el.children.length > 0) continue;
        if ((el.textContent || '').trim() !== name) continue;
        if (el.offsetParent === null) continue;
        var r = el.getBoundingClientRect();
        if (r.width < 6 || r.height < 6) continue;
        if (r.top < bestTop) { bestTop = r.top; best = el; }
      }
      if (!best) return '未找到「' + name + '」';
      try { best.click(); } catch (e) {}
      return '已点击「' + name + '」';
    } catch (e) {
      return '点击失败: ' + e;
    }
  };

  // ------------------------------------------------------------------
  // 登录页自动化：把二维码弄出来，并告诉原生层现在卡在哪一步
  //
  // 返回 'qr:<cx>,<cy>'  二维码已经在屏幕上了 → 直接扫，别再点（再点会把弹窗点掉）
  //      'modal'         登录弹层开着（二维码在 passport 的 iframe 里，人眼看得到，JS 取不到）
  //      'clicked:<坐标>' 刚替用户点开了登录入口
  //      'none'          页面上找不到登录入口 → 只能靠遥控器指针手工找
  // ------------------------------------------------------------------
  function __dyVis(el) {
    if (!el) return false;
    var r = el.getBoundingClientRect();
    if (r.width < 8 || r.height < 8) return false;
    if (r.bottom <= 0 || r.right <= 0) return false;
    if (r.top >= window.innerHeight || r.left >= window.innerWidth) return false;
    try {
      var st = window.getComputedStyle(el);
      if (st.display === 'none' || st.visibility === 'hidden') return false;
      if (parseFloat(st.opacity) === 0) return false;
    } catch (e) {}
    return true;
  }

  function __dyClick(el) {
    var t = el;
    try { t = el.closest('button, a, [role="button"], [tabindex]') || el; } catch (e) {}
    var b = t.getBoundingClientRect();
    var cx = Math.round(b.left + b.width / 2);
    var cy = Math.round(b.top + b.height / 2);
    try { t.click(); } catch (e) {}
    // 有些实现只认真正的指针事件，补一轮
    try {
      ['pointerdown', 'mousedown', 'pointerup', 'mouseup', 'click'].forEach(function (n) {
        var ev = document.createEvent('MouseEvents');
        ev.initMouseEvent(n, true, true, window, 1, cx, cy, cx, cy,
          false, false, false, false, 0, null);
        t.dispatchEvent(ev);
      });
    } catch (e) {}
    return cx + ',' + cy;
  }

  // ------------------------------------------------------------------
  //   __dytv_diag  页面到底加载到哪一步
  //   登录页一直转圈时，光看"没找到登录入口"分不清是网络慢、
  //   页面白屏（JS 挂了）、还是登录按钮被渲染到屏幕外。
  //   全部用 ASCII 返回，中文由 Java 侧拼，避免 evaluateJavascript
  //   把中文转成 \uXXXX 后显示成乱码。
  //   顺序：readyState|文本字数|图片数|视频数|页面宽x高|窗口宽x高|缩放|在线
  // ------------------------------------------------------------------
  window.__dytv_diag = function () {
    try {
      var de = document.documentElement;
      var b = document.body;
      var txt = '';
      try {
        txt = (b ? (b.innerText || b.textContent || '') : '').replace(/\s+/g, '');
      } catch (e) { txt = ''; }
      var zoom = Math.round((parseFloat(de.style.zoom || '1') || 1) * 100);
      return document.readyState + '|' + txt.length + '|'
           + document.querySelectorAll('img').length + '|'
           + document.querySelectorAll('video').length + '|'
           + Math.round(de.scrollWidth) + 'x' + Math.round(de.scrollHeight) + '|'
           + window.innerWidth + 'x' + window.innerHeight + '|'
           + zoom + '|' + (navigator.onLine === false ? '0' : '1');
    } catch (e) {
      return 'err|' + e;
    }
  };

  window.__dytv_loginScan = function () {
    try {
      // 1) 二维码已经出现了？
      var qrSel = ['img[src*="qrcode"]', 'img[src*="qr_code"]', 'img[src*="qr-code"]',
        'canvas[class*="qr"]', '[class*="qrcode"]', '[class*="qr-code"]'];
      for (var i = 0; i < qrSel.length; i++) {
        var ns = document.querySelectorAll(qrSel[i]);
        for (var j = 0; j < ns.length; j++) {
          if (!__dyVis(ns[j])) continue;
          var r = ns[j].getBoundingClientRect();
          if (r.width < 60) continue;         // 图标不是二维码
          return 'qr:' + Math.round(r.left + r.width / 2) + ',' + Math.round(r.top + r.height / 2);
        }
      }

      // 2) 弹层开着（二维码在 passport 的 iframe 里，读不到但人眼能扫）
      var mods = document.querySelectorAll('[class*="login-panel"], [class*="loginPanel"], ' +
        '[id*="login-panel"], [class*="login-modal"]');
      for (var m = 0; m < mods.length; m++) {
        if (__dyVis(mods[m])) return 'modal';
      }
      var ifr = document.querySelectorAll('iframe[src*="passport"], iframe[src*="login"]');
      for (var f = 0; f < ifr.length; f++) {
        if (__dyVis(ifr[f])) return 'modal';
      }

      // 3) 找登录入口替用户点开
      var bySel = document.querySelectorAll('[data-e2e="login-button"], .login-button, ' +
        '[class*="login-btn"], button[class*="login"]');
      for (var k = 0; k < bySel.length; k++) {
        if (!__dyVis(bySel[k])) continue;
        return 'clicked:' + __dyClick(bySel[k]);
      }

      var names = ['登录', '立即登录', '登录/注册', '未登录'];
      var all = document.querySelectorAll('span, div, a, button, p');
      for (var n = 0; n < names.length; n++) {
        for (var q = 0; q < all.length; q++) {
          var el = all[q];
          if (el.children && el.children.length > 0) continue;
          if ((el.textContent || '').trim() !== names[n]) continue;
          if (!__dyVis(el)) continue;
          return 'clicked:' + __dyClick(el);
        }
      }
      return 'none';
    } catch (e) {
      return 'err:' + e;
    }
  };

  // 老调用点兼容
  window.__dytv_showLogin = function () {
    return window.__dytv_loginScan();
  };

  // ------------------------------------------------------------------
  // 登录页的滚动与缩放
  //
  // 电视上没有滚轮也没有拖拽，页面比屏幕宽时右边一截（登录按钮就在那儿）
  // 永远看不到。两条对策：
  //   __dytv_pan  指针贴到边还按方向键 → 整体滚一段
  //   __dytv_fit  量一下页面实际宽度，等比缩到能完整塞进屏幕
  // ------------------------------------------------------------------
  // 按住方向键时，按键重复每 40~120ms 就来一次 pan，如果每次固定滚 35%，
  // 一秒能叠三四屏——用户看到的就是"0.1 秒窜到另一边"。
  // 所以单次位移改成按时间算：速度 × 距上次滚动的毫秒数，这样无论上层调多密，
  // 画面都是匀速滑过去的。
  var PAN_SPEED = 0.2;    // 屏/秒（按住 5 秒走完一屏，宁可慢）
  var PAN_MAX = 0.1;      // 单次最多 1/10 屏，也等于停顿 500ms 攒下的量
  var PAN_GAP = 500;      // 攒额度的时间上限，停多久都不会一次滚更远

  window.__dytv_pan = function (dx, dy, rx, ry) {
    try {
      var de = document.documentElement;
      var se = document.scrollingElement || de;
      var vw = window.innerWidth || de.clientWidth || 960;
      var vh = window.innerHeight || de.clientHeight || 540;

      var now = Date.now();
      var last = window.__dytv_panT || 0;
      var dt = last ? (now - last) : PAN_GAP;
      window.__dytv_panT = now;
      // 严格按「经过的时间」折距离：连发多少次都不会越过这条速度线。
      if (dt > PAN_GAP) dt = PAN_GAP;
      var ratio = (PAN_SPEED * Math.max(8, dt)) / 1000;
      if (ratio > PAN_MAX) ratio = PAN_MAX;
      var sx = Math.round(vw * ratio) * (dx || 0);
      var sy = Math.round(vh * ratio) * (dy || 0);

      // 「能不能滚」必须拿 window.innerWidth 来比，不能用 el.clientWidth：
      // 页面内容把 html 撑到 1523 时，html 的 clientWidth 也是 1523，
      // scrollWidth - clientWidth 恒等于 0 —— 右边明明还差三百多像素，
      // 却被判成"没得滚"。这就是"只检测当前页面、没检测未滚到的部分"。
      function canX(el) {
        var vis = (el === se || el === de) ? vw : el.clientWidth;
        return (el.scrollWidth - vis) > 8;
      }
      function canY(el) {
        var vis = (el === se || el === de) ? vh : el.clientHeight;
        return (el.scrollHeight - vis) > 8;
      }

      // scrollLeft += 同样受 smooth 影响，必须显式指定 instant。
      // 返回"实际挪了多少"：和请求量对不上，说明页面自己吸附（scroll-snap）
      // 或者根本不认这次滚动，界面上一眼能看出来。
      function put(el, ax) {
        var bl = el.scrollLeft, bt = el.scrollTop;
        var l = ax ? (el.scrollLeft + sx) : el.scrollLeft;
        var t = ax ? el.scrollTop : (el.scrollTop + sy);
        try {
          el.scrollTo({ left: l, top: t, behavior: 'instant' });
        } catch (e) {
          el.scrollLeft = l;
          el.scrollTop = t;
        }
        var mx = Math.round(el.scrollLeft - bl), my = Math.round(el.scrollTop - bt);
        return Math.abs(mx) + '/' + Math.abs(my);
      }

      // 1) 文档本身能滚就直接滚
      var needDocX = dx !== 0 && canX(se);
      var needDocY = dy !== 0 && canY(se);
      if (needDocX || needDocY) {
        var mv = needDocX ? put(se, true) : put(se, false);
        // 尺寸上溢出、实际推不动 = html/body 上挂了 overflow:hidden。
        // 放开成 auto 再滚一次；页面内容位置不变，只是多出一条
        // 移动端本来就不显示的滚动条。这一步不做，就会停在
        // "明明有内容却怎么按都不动"。
        if (mv === '0/0') {
          if (needDocX) de.style.overflowX = 'auto';
          if (needDocY) de.style.overflowY = 'auto';
          mv = needDocX ? put(se, true) : put(se, false);
        }
        if (mv !== '0/0') {
          return 'pan:win ' + Math.round(se.scrollLeft) + '/' + Math.round(se.scrollTop)
               + ' 步' + Math.abs(dx ? sx : sy) + '→' + mv;
        }
      }

      // 2) 文档滚不动：从"指针所在的点"往上逐级找能滚的容器。
      //    以前用屏幕中心，但指针在右边时中心那块往往不是滚动容器。
      var px = (typeof rx === 'number' ? rx : 0.5) * vw;
      var py = (typeof ry === 'number' ? ry : 0.5) * vh;
      px = Math.min(vw - 2, Math.max(1, px));
      py = Math.min(vh - 2, Math.max(1, py));

      var el = document.elementFromPoint(px, py);
      for (var i = 0; el && i < 20; i++, el = el.parentElement) {
        var okX = dx !== 0 && canX(el);
        var okY = dy !== 0 && canY(el);
        if (!okX && !okY) continue;
        var mv2 = okX ? put(el, true) : put(el, false);
        // 尺寸上溢出、但 scrollLeft 推不动 —— 多半是 overflow:hidden
        // 把内容裁掉了。直接放开成 auto，它立刻就能滚，内容位置不变，
        // 也不会像触摸滑动那样被页面当成手势。
        if (mv2 === '0/0') {
          if (okX && (el.scrollWidth - el.clientWidth) > 8) el.style.overflowX = 'auto';
          if (okY && (el.scrollHeight - el.clientHeight) > 8) el.style.overflowY = 'auto';
          mv2 = okX ? put(el, true) : put(el, false);
        }
        if (mv2 === '0/0') continue;      // 还是推不动，接着往上找
        return 'pan:box ' + Math.round(el.scrollLeft) + '/' + Math.round(el.scrollTop)
             + ' 步' + Math.abs(dx ? sx : sy) + '→' + mv2;
      }

      // 3) 一个能滚的容器都没有。但"滚不动"不等于"没有内容"：
      //    抖音把内容裁在 overflow:hidden 里、或用 transform 摆到屏幕外，
      //    scrollWidth 根本不涨。这时逐个元素量 getBoundingClientRect 的
      //    right/bottom（它不受裁剪影响），才能摸到"还没滚到的那一块"。
      //    扫描节流 600ms，避免每 60ms 遍历上千节点把页面拖卡。
      var offX = window.__dytv_offX || 0, offY = window.__dytv_offY || 0;
      if (!window.__dytv_scanT || now - window.__dytv_scanT > 600) {
        window.__dytv_scanT = now;
        var mr = vw, mb = vh;
        var list = document.body ? document.body.getElementsByTagName('*') : null;
        if (list) {
          var lim = Math.min(list.length, 1200);
          for (var k = 0; k < lim; k++) {
            var rr = list[k].getBoundingClientRect();
            if (rr.width < 2 || rr.height < 2) continue;
            // 已经平移过的页面，量出来的是平移后的坐标，要加回去
            if (rr.right - offX > mr) mr = rr.right - offX;
            if (rr.bottom - offY > mb) mb = rr.bottom - offY;
          }
        }
        window.__dytv_maxR = mr;
        window.__dytv_maxB = mb;
      }
      var maxR = window.__dytv_maxR || vw;
      var maxB = window.__dytv_maxB || vh;

      // 4) 有内容在屏幕外却滚不动 → 整页平移。
      //    给 html 加 transform，位移精确可控，也不经过手势识别——
      //    之前派发真实触摸滑动，被抖音理解成"切 tab / 返回"，
      //    一次就整页瞬移，那就是用户看到的"贴边就飞"。
      var limX = Math.max(0, maxR - vw - 8);
      var limY = Math.max(0, maxB - vh - 8);
      if ((dx !== 0 && limX > 0) || (dy !== 0 && limY > 0)) {
        var nx = Math.max(-limX, Math.min(0, offX - sx));
        var ny = Math.max(-limY, Math.min(0, offY - sy));
        var moved = (nx !== offX) || (ny !== offY);
        window.__dytv_offX = nx;
        window.__dytv_offY = ny;
        de.style.transformOrigin = '0 0';
        de.style.transform = 'translate(' + nx + 'px,' + ny + 'px)';
        return 'pan:move 偏' + Math.round(-nx) + '/' + Math.round(-ny)
             + ' 最多' + Math.round(limX) + '/' + Math.round(limY)
             + (moved ? '' : ' 已到边');
      }

      // 5) 量下来真的没有东西在屏幕外（两个数都接近 0）→ 什么都不做。
      return 'pan:flat 窗' + vw + ' 文档' + Math.round(se.scrollWidth)
           + ' 溢出' + Math.round(Math.max(0, maxR - vw)) + '/' + Math.round(Math.max(0, maxB - vh));
    } catch (e) {
      return 'pan:err ' + e;
    }
  };

  // ------------------------------------------------------------------
  // 往页面里填字（登录要输手机号 / 验证码）
  //
  // 直接 el.value = x 不行：React 这类框架监听的是原生 setter，
  // 赋值走的是被改写过的属性，框架收不到通知，界面上的字不会变。
  // 必须用原型上的原生 setter 赋值，再手动派发 input/change。
  // ------------------------------------------------------------------
  function visibleInput() {
    var list = document.querySelectorAll('input, textarea');
    for (var i = 0; i < list.length; i++) {
      var el = list[i];
      if (el.disabled || el.readOnly) continue;
      var r = el.getBoundingClientRect();
      if (r.width < 8 || r.height < 8) continue;
      var st = window.getComputedStyle(el);
      if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') continue;
      return el;
    }
    return null;
  }

  window.__dytv_focusInput = function (rx, ry) {
    try {
      // 先看指针底下有没有输入框，有就点它
      var vw = window.innerWidth, vh = window.innerHeight;
      var px = Math.min(vw - 2, Math.max(1, (typeof rx === 'number' ? rx : 0.5) * vw));
      var py = Math.min(vh - 2, Math.max(1, (typeof ry === 'number' ? ry : 0.5) * vh));
      var el = document.elementFromPoint(px, py);
      for (var i = 0; el && i < 8; i++, el = el.parentElement) {
        if (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA') {
          el.focus();
          return 'hit';
        }
      }
      var a = visibleInput();
      if (a) { a.focus(); return 'first'; }
      return 'no-input';
    } catch (e) {
      return 'err ' + e;
    }
  };

  window.__dytv_type = function (text) {
    try {
      var el = document.activeElement;
      if (!el || (el.tagName !== 'INPUT' && el.tagName !== 'TEXTAREA')) el = visibleInput();
      if (!el) return 'no-input';

      var proto = el.tagName === 'TEXTAREA'
        ? window.HTMLTextAreaElement.prototype
        : window.HTMLInputElement.prototype;
      var desc = Object.getOwnPropertyDescriptor(proto, 'value');
      if (desc && desc.set) desc.set.call(el, text);
      else el.value = text;

      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
      try {
        el.dispatchEvent(new KeyboardEvent('keyup', { bubbles: true }));
      } catch (e) {}
      return 'ok:' + el.value.length;
    } catch (e) {
      return 'err ' + e;
    }
  };

  window.__dytv_fit = function () {
    try {
      var de = document.documentElement;
      var before = de.scrollWidth;
      // 最多叠 3 次：缩放会让 scrollWidth 变化，一次不一定到位
      for (var i = 0; i < 3; i++) {
        var iw = window.innerWidth || de.clientWidth;
        var sw = de.scrollWidth;
        if (!sw || sw <= iw + 8) break;
        var z = parseFloat(de.style.zoom || '1') || 1;
        // 最多缩到一半：再小就看不清二维码了，剩下的交给"贴边滚动"
        var nz = Math.max(0.5, z * (iw / sw));
        if (Math.abs(nz - z) < 0.02) break;
        de.style.zoom = nz;
      }
      var zz = Math.round((parseFloat(de.style.zoom || '1') || 1) * 100);
      return 'fit ' + zz + '% ' + before + '→' + de.scrollWidth + ' 窗口' + window.innerWidth;
    } catch (e) {
      return 'fit:err ' + e;
    }
  };

  // ------------------------------------------------------------------
  // 补货：让页面自己往下滚，触发下一批 feed
  //
  // 实测结论：推荐页没有可滚动的容器（scrollHeight == clientHeight），
  // scrollTop 完全无效，真正生效的是 wheel / touch / 方向键。
  // 所以这里三条一起发，哪条被认都行。
  // ------------------------------------------------------------------
  var moreTimer = null;

  function swipeDown() {
    try {
      var cx = Math.round(window.innerWidth / 2);
      var cy = Math.round(window.innerHeight * 0.65);
      var tgt = document.elementFromPoint(cx, cy) || document.body;

      // 1) 触摸序列（最像真人，优先）
      if (window.TouchEvent && window.Touch) {
        try {
          var mk = function (type, y) {
            var t = new Touch({ identifier: 1, target: tgt, clientX: cx, clientY: y });
            var empty = (type === 'touchend' || type === 'touchcancel');
            tgt.dispatchEvent(new TouchEvent(type, {
              touches: empty ? [] : [t],
              targetTouches: empty ? [] : [t],
              changedTouches: [t],
              bubbles: true, cancelable: true
            }));
          };
          mk('touchstart', cy);
          var steps = [0.25, 0.5, 0.75, 1.0];
          for (var i = 0; i < steps.length; i++) {
            mk('touchmove', cy - Math.round(300 * steps[i]));
          }
          mk('touchend', cy - 300);
        } catch (e) {}
      }

      // 2) wheel
      if (window.WheelEvent) {
        tgt.dispatchEvent(new WheelEvent('wheel', {
          deltaY: 900, deltaMode: 0, bubbles: true, cancelable: true, view: window
        }));
      }

      // 3) 方向键
      if (window.KeyboardEvent) {
        document.dispatchEvent(new KeyboardEvent('keydown', {
          keyCode: 40, which: 40, key: 'ArrowDown', bubbles: true
        }));
      }
    } catch (e) {}
  }

  /**
   * @param times 连续滚几次，每次间隔 1.6s（够页面发一次 feed 请求）
   */
  window.__dytv_more = function (times) {
    var max = times || 3;
    if (moreTimer) { clearInterval(moreTimer); moreTimer = null; }
    var n = 0;
    swipeDown();  // 立刻来一次，别等 1.6 秒
    moreTimer = setInterval(function () {
      n++;
      if (n >= max) {
        clearInterval(moreTimer);
        moreTimer = null;
        return;
      }
      swipeDown();
    }, 1600);
    return '补货 x' + max;
  };

  window.__dytv_intel = function () {
    try {
      var parts = [];
      parts.push('path=' + location.pathname);
      parts.push('video=' + document.querySelectorAll('video').length);
      parts.push('feedHits=' + feedHits);
      return parts.join(' | ');
    } catch (e) {
      return 'err';
    }
  };

  // ------------------------------------------------------------------
  // 点赞 / 收藏
  //
  // 这两个是"写"接口，必须由页面自己发：cookie、Referer、风控指纹全绑在
  // douyin.com 这个 origin 上，原生层拼出来的请求一定被拒。
  //
  // 两道保险：
  //   1) 先用页面 fetch 直调接口（快，不依赖 DOM）
  //   2) 接口被拒就尝试点页面里那条视频的按钮（慢，但走的是页面自己的逻辑）
  // 两条都不成就把原因回传，宁可告诉用户失败，也不假装成功。
  // ------------------------------------------------------------------
  function actionUrl(path, awemeId, extra) {
    var p = {
      device_platform: 'webapp',
      aid: '6383',
      channel: 'channel_pc_web',
      pc_client_type: '1',
      version_code: '170400',
      version_name: '17.4.0',
      cookie_enabled: 'true',
      platform: 'PC',
      screen_width: String(window.screen.width),
      screen_height: String(window.screen.height),
      browser_language: navigator.language || 'zh-CN',
      browser_platform: navigator.platform || 'Win32',
      aweme_id: awemeId
    };
    for (var k in extra) p[k] = extra[k];
    var qs = Object.keys(p).map(function (k) {
      return encodeURIComponent(k) + '=' + encodeURIComponent(p[k]);
    }).join('&');
    return 'https://www.douyin.com' + path + '?' + qs;
  }

  /** 在页面里找那条视频自己的按钮。找不到就返回 false，绝不乱点别人的 */
  function clickOwnButton(kind, awemeId) {
    try {
      var link = document.querySelector('a[href*="/video/' + awemeId + '"]');
      if (!link) return false;

      var sel = kind === 'digg'
        ? '[data-e2e*="digg"], [aria-label*="点赞"], [aria-label*="赞"]'
        : '[data-e2e*="collect"], [aria-label*="收藏"]';

      var scope = link;
      for (var up = 0; up < 6 && scope; up++) {
        var el = scope.querySelector(sel);
        if (el) { el.click(); return true; }
        scope = scope.parentElement;
      }
    } catch (e) {}
    return false;
  }

  window.__dytv_action = function (kind, awemeId, on) {
    var path = kind === 'digg'
      ? '/aweme/v1/web/commit/item/digg/'
      : '/aweme/v1/web/commit/item/collect/';
    var extra = kind === 'digg'
      ? { type: on ? '1' : '0' }
      : { action: on ? '1' : '0' };

    var url = actionUrl(path, awemeId, extra);
    fetch(url, { method: 'GET', credentials: 'include' })
      .then(function (r) { return r.text(); })
      .then(function (t) {
        var sc = -1, msg = '';
        try {
          var j = JSON.parse(t);
          sc = (typeof j.status_code === 'number') ? j.status_code : -2;
          msg = j.status_msg || '';
        } catch (e) { sc = -2; msg = (t || '').substring(0, 60); }

        if (sc === 0) {
          DYBridge.onAction(kind, awemeId, true, '');
          return;
        }
        // 接口拒绝：多半是缺 a_bogus 签名。退一步点页面上的按钮
        var clicked = clickOwnButton(kind, awemeId);
        if (clicked) {
          // 按钮点下去了，但拿不到服务端回执，只能说"已点，未校验"
          DYBridge.onAction(kind, awemeId, true,
            '已点页面按钮，未校验（接口 code=' + sc + '）');
        } else {
          DYBridge.onAction(kind, awemeId, false,
            'code=' + sc + (msg ? ' ' + msg : '') + '，页面里也没找到按钮');
        }
      })
      .catch(function (e) {
        DYBridge.onAction(kind, awemeId, false, '请求异常 ' + e);
      });

    return 'sent';
  };
})();
