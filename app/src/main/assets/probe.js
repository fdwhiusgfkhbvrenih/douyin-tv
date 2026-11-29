/*
 * 抖音TV 体检 —— 注入脚本 v0.2
 *
 * 第一版只做"旁听"，结果暴露出两个问题：
 *   1. 首页被重定向到 /jingxuan（精选），不是推荐流
 *   2. 精选页首屏数据是服务端直出，根本不发 XHR，滚动也没生效
 *
 * 这一版补上：
 *   · 读 RENDER_DATA（首屏直出的数据）
 *   · 点「推荐」tab
 *   · 更强的滚动（容器 scrollTop + 真实触摸序列 + wheel）
 *   · DOM 情报（tab 列表、滚动容器、video 数量），失败时能定位原因
 */
(function () {
  if (window.__dytv_probe) {
    try { DYBridge.log('注入脚本已存在，跳过'); } catch (e) {}
    return;
  }
  window.__dytv_probe = 1;

  var seq = 0;
  var MATCH = /\/aweme\/v1\//;

  function send(url, status, body) {
    if (typeof body !== 'string' || body.length < 40) return;
    try {
      seq++;
      if (body.length > 3 * 1024 * 1024) body = body.substring(0, 3 * 1024 * 1024);
      DYBridge.onHit(seq, String(url).substring(0, 600), status, body.length, body);
    } catch (e) {
      try { DYBridge.log('回传失败: ' + e); } catch (e2) {}
    }
  }

  // ---- fetch ----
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

  // ---- XMLHttpRequest ----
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

  try {
    DYBridge.log('注入成功 | fetch=' + (!!origFetch) + ' | xhr=' + (!!window.XMLHttpRequest)
      + ' | ua=' + (navigator.userAgent.indexOf('Windows') > -1 ? 'desktop' : 'mobile'));
  } catch (e) {}

  // ------------------------------------------------------------------
  // 首屏直出的数据：抖音把它塞在 <script id="RENDER_DATA">
  // ------------------------------------------------------------------
  window.__dytv_readRender = function () {
    try {
      var el = document.getElementById('RENDER_DATA') || document.getElementById('__NEXT_DATA__');
      if (!el) return 'RENDER_DATA 不存在';
      var t = el.textContent || '';
      var ids = (t.match(/aweme_id/g) || []).length;
      return 'len=' + t.length + ' | aweme_id 出现 ' + ids + ' 次';
    } catch (e) {
      return '读取失败: ' + e;
    }
  };

  // ------------------------------------------------------------------
  // 点 tab（推荐 / 精选 / 关注 …）
  // ------------------------------------------------------------------
  window.__dytv_clickTab = function (name) {
    try {
      var best = null;
      var bestTop = 1e9;
      var all = document.querySelectorAll('span, div, a, li, button, p');
      for (var i = 0; i < all.length; i++) {
        var el = all[i];
        if (el.children && el.children.length > 0) continue;
        var tx = (el.textContent || '').trim();
        if (tx !== name) continue;
        if (el.offsetParent === null) continue;
        var r = el.getBoundingClientRect();
        if (r.width < 6 || r.height < 6) continue;
        if (r.top < bestTop) { bestTop = r.top; best = el; }
      }
      if (!best) return '未找到「' + name + '」';

      var box = best.getBoundingClientRect();
      var cx = box.left + box.width / 2;
      var cy = box.top + box.height / 2;

      try { best.click(); } catch (e) {}
      // 有些实现只认真正的指针事件，补一轮
      try {
        ['pointerdown', 'mousedown', 'pointerup', 'mouseup', 'click'].forEach(function (t) {
          var ev = document.createEvent('MouseEvents');
          ev.initMouseEvent(t, true, true, window, 1, cx, cy, cx, cy, false, false, false, false, 0, null);
          best.dispatchEvent(ev);
        });
      } catch (e) {}

      return '已点击「' + name + '」@top=' + Math.round(box.top);
    } catch (e) {
      return '点击失败: ' + e;
    }
  };

  // ------------------------------------------------------------------
  // DOM 情报：失败时靠它定位原因，别再靠猜
  // ------------------------------------------------------------------
  window.__dytv_intel = function () {
    try {
      var parts = [];
      parts.push('path=' + location.pathname);

      var tabs = [];
      var cands = document.querySelectorAll('span, div, a, li, button');
      for (var i = 0; i < cands.length && tabs.length < 14; i++) {
        var el = cands[i];
        if (el.children && el.children.length > 0) continue;
        var tx = (el.textContent || '').trim();
        if (!tx || tx.length > 5) continue;
        if (el.offsetParent === null) continue;
        var r = el.getBoundingClientRect();
        if (r.top > 240 || r.width < 10) continue;
        if (tabs.indexOf(tx) < 0) tabs.push(tx);
      }
      parts.push('顶部=' + (tabs.length ? tabs.join('/') : '无'));

      var best = null, bestDelta = 0;
      var sca = document.querySelectorAll('div, main, section');
      for (var j = 0; j < sca.length; j++) {
        var e = sca[j];
        var d = e.scrollHeight - e.clientHeight;
        if (d > bestDelta && e.clientHeight > 200) { bestDelta = d; best = e; }
      }
      if (best) {
        var nm = best.id || (typeof best.className === 'string' ? best.className : '') || best.tagName;
        parts.push('可滚动=' + String(nm).substring(0, 24)
          + '(' + Math.round(best.clientHeight) + '/' + Math.round(best.scrollHeight) + ')');
      } else {
        parts.push('可滚动=无');
      }

      parts.push('video=' + document.querySelectorAll('video').length);
      parts.push('RENDER_DATA=' + (document.getElementById('RENDER_DATA') ? '有' : '无'));
      return parts.join(' | ');
    } catch (e) {
      return '情报采集失败: ' + e;
    }
  };

  // ------------------------------------------------------------------
  // 滚动：容器 scrollTop + window.scrollBy + 触摸序列 + wheel
  // ------------------------------------------------------------------
  window.__dytv_scroll = function (times) {
    var n = 0;
    var max = times || 6;
    var timer = setInterval(function () {
      n++;
      if (n > max) { clearInterval(timer); return; }
      try {
        var best = null, bestDelta = 0;
        var sca = document.querySelectorAll('div, main, section');
        for (var j = 0; j < sca.length; j++) {
          var e = sca[j];
          var d = e.scrollHeight - e.clientHeight;
          if (d > bestDelta && e.clientHeight > 200) { bestDelta = d; best = e; }
        }
        if (best) {
          best.scrollTop = best.scrollTop + best.clientHeight * 0.9;
          best.dispatchEvent(new Event('scroll', { bubbles: true }));
        }
        window.scrollBy(0, Math.round(window.innerHeight * 0.9));

        var cx = Math.round(window.innerWidth / 2);
        var cy = Math.round(window.innerHeight * 0.7);
        var tgt = document.elementFromPoint(cx, cy) || document.body;

        if (window.TouchEvent && window.Touch) {
          try {
            var mk = function (type, y) {
              var t = new Touch({ identifier: 1, target: tgt, clientX: cx, clientY: y });
              var empty = (type === 'touchend');
              tgt.dispatchEvent(new TouchEvent(type, {
                touches: empty ? [] : [t],
                targetTouches: empty ? [] : [t],
                changedTouches: [t],
                bubbles: true, cancelable: true
              }));
            };
            mk('touchstart', cy);
            mk('touchmove', cy - 260);
            mk('touchend', cy - 260);
          } catch (e) {}
        }

        if (window.WheelEvent) {
          tgt.dispatchEvent(new WheelEvent('wheel', {
            deltaY: 900, deltaMode: 0, bubbles: true, cancelable: true, view: window
          }));
        }
        if (window.KeyboardEvent) {
          document.dispatchEvent(new KeyboardEvent('keydown', {
            keyCode: 40, which: 40, key: 'ArrowDown', bubbles: true
          }));
        }
      } catch (e) {}
    }, 3200);
    return max;
  };

  // ------------------------------------------------------------------
  // 登录页自动化（与 engine.js 同一份实现，体检页也要能替用户点开登录）
  // 返回 'qr:<cx>,<cy>' / 'modal' / 'clicked:<坐标>' / 'none'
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

  window.__dytv_loginScan = function () {
    try {
      var qrSel = ['img[src*="qrcode"]', 'img[src*="qr_code"]', 'img[src*="qr-code"]',
        'canvas[class*="qr"]', '[class*="qrcode"]', '[class*="qr-code"]'];
      for (var i = 0; i < qrSel.length; i++) {
        var ns = document.querySelectorAll(qrSel[i]);
        for (var j = 0; j < ns.length; j++) {
          if (!__dyVis(ns[j])) continue;
          var r = ns[j].getBoundingClientRect();
          if (r.width < 60) continue;
          return 'qr:' + Math.round(r.left + r.width / 2) + ',' + Math.round(r.top + r.height / 2);
        }
      }

      var mods = document.querySelectorAll('[class*="login-panel"], [class*="loginPanel"], ' +
        '[id*="login-panel"], [class*="login-modal"]');
      for (var m = 0; m < mods.length; m++) {
        if (__dyVis(mods[m])) return 'modal';
      }
      var ifr = document.querySelectorAll('iframe[src*="passport"], iframe[src*="login"]');
      for (var f = 0; f < ifr.length; f++) {
        if (__dyVis(ifr[f])) return 'modal';
      }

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
  window.__dytv_pan = function (dx, dy, rx, ry) {
    try {
      var de = document.documentElement;
      var se = document.scrollingElement || de;
      var vw = window.innerWidth || de.clientWidth || 960;
      var vh = window.innerHeight || de.clientHeight || 540;
      var sx = Math.round(vw * 0.35) * (dx || 0);
      var sy = Math.round(vh * 0.35) * (dy || 0);

      // 用"尺寸差"判断能不能滚，不要用"滚完再看挪了几像素"——
      // 页面一旦带 scroll-behavior:smooth，滚动是动画的，紧接着读位置
      // 永远是 0，会被误判成"滚不动"（这就是上一版贴边不滚的根因）。
      function canX(el) { return (el.scrollWidth - el.clientWidth) > 8; }
      function canY(el) { return (el.scrollHeight - el.clientHeight) > 8; }

      // scrollLeft += 同样受 smooth 影响，必须显式指定 instant
      function put(el, ax) {
        var l = ax ? (el.scrollLeft + sx) : el.scrollLeft;
        var t = ax ? el.scrollTop : (el.scrollTop + sy);
        try {
          el.scrollTo({ left: l, top: t, behavior: 'instant' });
        } catch (e) {
          el.scrollLeft = l;
          el.scrollTop = t;
        }
        return true;
      }

      // 1) 文档本身能滚就直接滚
      var needDocX = dx !== 0 && canX(se);
      var needDocY = dy !== 0 && canY(se);
      if (needDocX || needDocY) {
        if (needDocX) put(se, true);
        if (needDocY) put(se, false);
        return 'pan:win ' + Math.round(se.scrollLeft) + '/' + Math.round(se.scrollTop);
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
        if (okX) put(el, true);
        if (okY) put(el, false);
        return 'pan:box ' + Math.round(el.scrollLeft) + '/' + Math.round(el.scrollTop);
      }

      return 'pan:none 文档' + Math.round(se.scrollWidth) + '>窗' + vw
           + ' 竖' + Math.round(se.scrollHeight) + '>窗' + vh
           + ' 缩' + Math.round((parseFloat(de.style.zoom || '1') || 1) * 100) + '%';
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
