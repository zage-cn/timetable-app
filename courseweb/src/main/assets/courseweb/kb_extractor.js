/*!
 * kb-extractor.js —— 教务课表页面提取脚本
 * 版本：1.0.0 / schemaVersion 1
 * 运行环境：Android WebView（evaluateJavascript 注入），ES5 语法，兼容 Chrome 60 级内核
 *
 * 合规约束（对应产品文档第七章 C 段）：
 *   S-14 只读 DOM，绝不发起 XHR / fetch / WebSocket / 图片加载
 *   S-15 不修改页面 DOM，不点击按钮，不模拟用户操作
 *   S-16 全文 ES5：无箭头函数、无 let/const、无模板字符串、无 async/await、无可选链
 *   S-17 单次回传上限 512KB，超限自动降级并告警
 *   S-18 结果带 extractorVersion
 *
 * 用法（原生侧）：
 *   1) webView.evaluateJavascript(JS_SOURCE, null);                  // 注入定义，不执行抓取
 *   2) webView.evaluateJavascript("KBExtractor.start()", null);      // 异步：等渲染 → 抓取
 *   3) webView.evaluateJavascript("KBExtractor.poll()", callback);   // 轮询取结果，空串=未完成
 *   或   webView.evaluateJavascript("KBExtractor.runNow()", callback); // 同步：立即抓取
 *
 * 注意：evaluateJavascript 回调收到的是"JSON 字符串的 JSON 编码"，即多一层引号，原生需反转义一次。
 */
;(function (root) {
  'use strict';

  /* ============================================================================
   * 0. 配置区 —— 学校页面改版时，绝大多数情况只改这一块
   * ==========================================================================*/
  var CONFIG = {
    version: '1.0.0',
    schemaVersion: 1,

    /* 是否在 JS 内直接产出课程条目（true = 方便；false = 只回传 raw 快照，交给 Kotlin 解析，严格贴合文档 6.6） */
    emitParsedCourses: true,

    /* 是否把同一门课的多节课合并为一条（sessions 多值）；false 则一格一条 */
    groupSessions: true,

    /* 总周数，原生可用 KBExtractor.config({totalWeeks: 18}) 覆盖 */
    totalWeeks: 20,

    /* 单次回传上限，字节 */
    maxBytes: 512 * 1024,

    /* 渲染等待参数（对应文档 2.1 #6） */
    wait: {
      maxWaitMs: 15000,   // 最长等待
      pollMs: 200,        // 轮询间隔
      stableTimes: 2,     // 连续 N 次快照一致视为稳定
      minTextLen: 40      // 页面可见文本达到该长度才认为"渲染已开始"
    },

    /* 选择器：按优先级从上到下尝试，命中即用 */
    selectors: {
      /* 课表表格（容器级选择器写在前面，最后一条 table 是兜底） */
      tables: [
        '#kbtable',
        '#timetable',
        'table#kbtable',
        'table.timetable',
        '.timetable table',
        '.kb-table',
        '.kbContent table',
        '#table1',
        'table[class*="kb"]',
        'table[class*="course"]',
        'table[id*="kb"]',
        'table[id*="course"]',
        'table'
      ],
      /* 作息时间表（可选，命中则用它生成 timeSlots，否则用默认模板） */
      scheduleTables: ['#sjdstable', '.sjdstable', '.schedule-table', 'table[class*="time"]'],
      /* 课表可能在 iframe 里（仅同源可读） */
      frames: 'iframe',
      /* 学期信息节点（读不到就留空，由原生按设置补齐） */
      termNodes: ['.term', '#term', '.xq', '#xq', '.semester', '#semester', 'h1', 'h2']
    },

    /* 识别规则：正则集中在这里，换个学校/改个版只改这些 */
    rules: {
      /* 星期表头："星期一" / "周一" / "礼拜一" / "周1" */
      dayHeader: /^(?:星期|周|礼拜)\s*([一二三四五六日天1-7])/,
      dayAlias: { '一': 1, '二': 2, '三': 3, '四': 4, '五': 5, '六': 6, '日': 7, '天': 7, '1': 1, '2': 2, '3': 3, '4': 4, '5': 5, '6': 6, '7': 7 },
      /* "上午/下午/晚上"这类整行分隔 */
      noonRow: /^(上午|下午|中午|晚上|早自习|午休|晚自习|休息)$/,
      /* 地点关键词；宁可少判，也不要吃掉课名（"程序设计实验"不能被当地点） */
      location: /(教学楼|实验楼|实验室|实验中心|楼|室|馆|场|中心|校区|机房|栋|层|幢|教[一二三四五六七八九十\d]|#\d|[A-Za-z]\s?\d{2,4})/,
      /* "教师：" 这类带标签的行 */
      teacherLabel: /^(教师|老师|任课教师|授课教师|主讲)\s*[:：]/,
      /* 带标签的字段行 */
      fieldLabel: /^(课程名称|课程|科目|教师|老师|任课教师|授课教师|地点|教室|上课地点|周次|上课周次)\s*[:：]\s*(.+)$/
    },

    /* 默认作息模板：12 节。原生可用 config 覆盖为学校真实作息 */
    slotTemplate: [
      ['08:00', '08:45'], ['08:55', '09:40'], ['10:00', '10:45'], ['10:55', '11:40'],
      ['14:00', '14:45'], ['14:55', '15:40'], ['16:00', '16:45'], ['16:55', '17:40'],
      ['19:00', '19:45'], ['19:55', '20:40'], ['20:50', '21:35'], ['21:45', '22:30']
    ],

    /* 容量保护，防 OOM / 主线程卡顿 */
    limit: { maxCellText: 400, maxCourses: 300, maxGridCells: 2000 }
  };

  /* ============================================================================
   * 1. 基础工具（ES5）
   * ==========================================================================*/
  var STATE = { running: false, result: '', timer: null };

  function now() { return new Date().getTime(); }

  function trim(s) {
    return String(s == null ? '' : s).replace(/^[\s\u00a0\u3000]+|[\s\u00a0\u3000]+$/g, '');
  }

  /* 全角转半角 + 空白压缩，所有文本进入正则前都先过这里 */
  function norm(s) {
    s = String(s == null ? '' : s);
    s = s.replace(/[\uff01-\uff5e]/g, function (ch) {
      return String.fromCharCode(ch.charCodeAt(0) - 0xfee0);
    });
    s = s.replace(/\u3000/g, ' ').replace(/[\u00a0\r\t]/g, ' ');
    return trim(s.replace(/ {2,}/g, ' '));
  }

  function pad2(n) {
    n = parseInt(n, 10);
    if (isNaN(n)) return '00';
    return (n < 10 ? '0' : '') + n;
  }

  function decodeEntities(s) {
    return String(s)
      .replace(/&nbsp;/gi, ' ')
      .replace(/&lt;/gi, '<')
      .replace(/&gt;/gi, '>')
      .replace(/&quot;/gi, '"')
      .replace(/&#39;|&apos;/gi, "'")
      .replace(/&#x([0-9a-f]+);/gi, function (m, h) { return String.fromCharCode(parseInt(h, 16)); })
      .replace(/&#(\d+);/g, function (m, d) { return String.fromCharCode(parseInt(d, 10)); })
      .replace(/&amp;/gi, '&');
  }

  /* 中文数字 → 阿拉伯数字（只处理 1..99，够周次/节次用） */
  function cnNum(t) {
    var map = { '零': 0, '一': 1, '二': 2, '三': 3, '四': 4, '五': 5, '六': 6, '七': 7, '八': 8, '九': 9 };
    if (!t) return NaN;
    if (t === '十') return 10;
    if (t.length === 1) return map.hasOwnProperty(t) ? map[t] : NaN;
    if (t.charAt(0) === '十') {
      var r1 = map[t.charAt(1)];
      return isNaN(r1) ? NaN : 10 + r1;
    }
    if (t.charAt(1) === '十') {
      var base = map[t.charAt(0)] * 10;
      if (isNaN(base)) return NaN;
      if (t.length === 2) return base;
      var r2 = map[t.charAt(2)];
      return isNaN(r2) ? NaN : base + r2;
    }
    return NaN;
  }

  function cnToArabic(s) {
    return s.replace(/[一二三四五六七八九十]{1,3}/g, function (m) {
      var n = cnNum(m);
      return isNaN(n) ? m : String(n);
    });
  }

  /* HTML → 纯文本行数组。先把标签换成换行符，再整体去标签，全程不写回 DOM */
  function htmlToLines(html) {
    var s = String(html == null ? '' : html);
    s = s.replace(/<script[\s\S]*?<\/script>/gi, ' ')
         .replace(/<style[\s\S]*?<\/style>/gi, ' ')
         .replace(/<br\s*\/?>/gi, '\n')
         .replace(/<hr[^>]*>/gi, '\n__KB_SEP__\n')
         .replace(/<\/(div|p|li|tr|h[1-6]|section|dd|dt|table|ul|ol)>/gi, '\n')
         .replace(/<[^>]*>/g, '');
    s = decodeEntities(s);
    var raw = s.split('\n');
    var out = [];
    for (var i = 0; i < raw.length; i++) {
      var line = norm(raw[i]);
      if (line) out.push(line);
    }
    return out;
  }

  function isSeparator(line) {
    return /^(__KB_SEP__|[-—_=·*~]{2,})$/.test(line);
  }

  function safeStringify(obj) {
    try { return JSON.stringify(obj); } catch (e) { return '{"ok":false,"error":{"code":"STRINGIFY_FAILED"}}'; }
  }

  function isPlainObject(o) {
    return !!o && typeof o === 'object' && Object.prototype.toString.call(o) === '[object Object]';
  }

  function mergeConfig(dst, src) {
    for (var k in src) {
      if (!src.hasOwnProperty(k)) continue;
      /* 只对"纯对象"递归，正则 / 数组 / Date 一律整体替换 */
      if (isPlainObject(src[k]) && isPlainObject(dst[k])) {
        mergeConfig(dst[k], src[k]);
      } else {
        dst[k] = src[k];
      }
    }
    return dst;
  }

  /* 稳定 8 位十六进制哈希（FNV-1a 32bit），用于课程 id / sessionId */
  function hash8(str) {
    var s = String(str == null ? '' : str);
    var h = 0x811c9dc5;
    for (var i = 0; i < s.length; i++) {
      h ^= s.charCodeAt(i);
      h = (h + ((h << 1) + (h << 4) + (h << 7) + (h << 8) + (h << 24))) >>> 0;
    }
    return ('0000000' + h.toString(16)).slice(-8);
  }

  function isoNow() {
    var d = new Date();
    var off = -d.getTimezoneOffset();
    var sign = off >= 0 ? '+' : '-';
    var abs = Math.abs(off);
    return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) +
      'T' + pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ':' + pad2(d.getSeconds()) +
      sign + pad2(Math.floor(abs / 60)) + ':' + pad2(abs % 60);
  }

  /* 去掉 query / fragment，避免把 token 之类的串进结果（S-25 同源要求） */
  function stripQuery(url) {
    return String(url == null ? '' : url).replace(/[?#].*$/, '');
  }

  function pushWarn(list, code, message, courseId) {
    for (var i = 0; i < list.length; i++) {
      if (list[i].code === code && list[i].message === message) return;
    }
    list.push({ code: code, message: message, courseId: courseId || null });
  }

  /* ============================================================================
   * 2. 转换函数①：周次解析（"1-8,10-16周(双)" → [2,4,6,8,10,12,14,16]）
   * ==========================================================================*/
  function weekInfo(raw) {
    var res = { ok: false, weeks: [], parity: 'all', raw: trim(raw) };
    if (!res.raw) return res;

    var s = norm(res.raw);
    /* 明显不是周次文本的先挡掉：节次、时间、超长行 */
    if (s.length > 30) return res;
    if (s.indexOf('节') >= 0 || /\d{1,2}:\d{2}/.test(s)) return res;
    s = cnToArabic(s);

    /* 单双周标记 */
    if (/单/.test(s)) res.parity = 'odd';
    else if (/双/.test(s)) res.parity = 'even';

    /* 去掉"第""周""共xx周"等噪声与括号内容（括号里的单/双已提取） */
    s = s.replace(/[（(][^)）]*[)）]/g, ' ');
    s = s.replace(/第|周次|周|共|上课/g, ' ');
    s = s.replace(/[~—–－]/g, '-').replace(/至|到/g, '-');
    s = s.replace(/[，、;；]/g, ',');
    s = s.replace(/[^\d,\-\s]/g, ' ');
    s = s.replace(/\s+/g, '');

    var tokens = s.split(/[,\-]{2,}/).join(',').split(',');
    var set = {};
    var total = parseInt(CONFIG.totalWeeks, 10) || 20;

    for (var i = 0; i < tokens.length; i++) {
      var tk = tokens[i];
      if (!tk) continue;
      var m = tk.match(/^(\d{1,2})-(\d{1,2})$/);
      if (m) {
        var a = parseInt(m[1], 10), b = parseInt(m[2], 10);
        if (a > b) { var t = a; a = b; b = t; }
        for (var w = a; w <= b && w <= 60; w++) set[w] = 1;
        continue;
      }
      if (/^\d{1,2}$/.test(tk)) set[parseInt(tk, 10)] = 1;
    }

    var weeks = [];
    for (var k in set) {
      if (!set.hasOwnProperty(k)) continue;
      var n = parseInt(k, 10);
      if (n < 1 || n > 60) continue;
      if (total > 0 && n > total) continue;
      if (res.parity === 'odd' && n % 2 === 0) continue;
      if (res.parity === 'even' && n % 2 === 1) continue;
      weeks.push(n);
    }

    /* 只有"单周/双周"没有数字：按总周数展开 */
    if (!weeks.length && res.parity !== 'all' && total > 0) {
      for (var x = 1; x <= total; x++) {
        if (res.parity === 'odd' && x % 2 === 0) continue;
        if (res.parity === 'even' && x % 2 === 1) continue;
        weeks.push(x);
      }
    }

    weeks.sort(function (a, b) { return a - b; });
    var uniq = [];
    for (var j = 0; j < weeks.length; j++) {
      if (uniq.length === 0 || uniq[uniq.length - 1] !== weeks[j]) uniq.push(weeks[j]);
    }
    res.weeks = uniq;
    res.ok = uniq.length > 0;
    return res;
  }

  /* 判断"这一行是不是周次行"。weekInfo 是纯粹的字符串转换，
     这里再加一层场景判断，避免把"周一讲座"这类课名误当周次。 */
  function isWeekLine(line) {
    var s = norm(line);
    if (!s || s.length > 30) return false;
    if (s.indexOf('节') >= 0 || /\d{1,2}:\d{2}/.test(s)) return false;
    if (/^周[一二三四五六日天]/.test(s)) return false;                 /* 周一xxx = 课名 */
    if (/^周[一二三四五六七八九十\d]$/.test(s)) return false;           /* "周八" = 人名，不是周次 */
    if (!/周|[单双]/.test(s) && !/^[\d\s,，、\-~—–至到()（）第]+$/.test(s)) return false;
    return weekInfo(s).ok;
  }

  /* 周次数组 → 紧凑文本，给 UI 展示用 */
  function weeksToText(weeks) {
    var a = (weeks || []).slice().sort(function (x, y) { return x - y; });
    if (!a.length) return '';
    var parts = [], start = a[0], prev = a[0];
    for (var i = 1; i <= a.length; i++) {
      var v = a[i];
      if (i < a.length && v === prev + 1) { prev = v; continue; }
      parts.push(start === prev ? String(start) : start + '-' + prev);
      if (i < a.length) { start = prev = v; }
    }
    return parts.join(',') + '周';
  }

  /* 开学第一周周一 + 某天 → 教学周序号（1-based，周一为一周开始） */
  function parseDateOnly(v) {
    if (v instanceof Date) return isNaN(v.getTime()) ? null : v;
    var m = String(v || '').match(/^(\d{4})[-/](\d{1,2})[-/](\d{1,2})/);
    if (!m) return null;
    return new Date(parseInt(m[1], 10), parseInt(m[2], 10) - 1, parseInt(m[3], 10));
  }

  function mondayOf(d) {
    var x = new Date(d.getFullYear(), d.getMonth(), d.getDate());
    var wd = x.getDay();               // 0=周日
    var delta = wd === 0 ? -6 : 1 - wd;
    return new Date(x.getFullYear(), x.getMonth(), x.getDate() + delta);
  }

  function weekIndexFromDate(startDate, date) {
    var s = parseDateOnly(startDate);
    var d = parseDateOnly(date) || new Date();
    if (!s) return null;
    var diff = Math.round((mondayOf(d).getTime() - mondayOf(s).getTime()) / (86400000 * 7));
    return diff + 1;
  }

  /* ============================================================================
   * 3. 转换函数②：节次 / 作息时间
   * ==========================================================================*/
  /* "第1-2节" / "1-2" / "第一节" / "上午1-2节" → {start, end} */
  function parseSlot(text) {
    var lines = String(text == null ? '' : text).split(/\n/);
    for (var i = 0; i < lines.length; i++) {
      var s = norm(lines[i]);
      if (!s || s.length > 14) continue;
      if (s.indexOf(':') >= 0 || s.indexOf('：') >= 0) continue;  /* 带时间的是作息行，不是节次 */
      if (CONFIG.rules.noonRow.test(s)) return { noon: true };
      var m = s.match(/第?\s*(\d{1,2})\s*[-~—–至到]\s*(\d{1,2})\s*节?/);
      if (m) return { start: parseInt(m[1], 10), end: parseInt(m[2], 10) };
      m = s.match(/第\s*(\d{1,2})\s*节/);
      if (m) return { start: parseInt(m[1], 10), end: parseInt(m[1], 10) };
      m = s.match(/^\(?(\d{1,2})\)?$/);
      if (m) return { start: parseInt(m[1], 10), end: parseInt(m[1], 10) };
      m = s.match(/^(\d{1,2})\s+(\d{1,2})$/);
      if (m) return { start: parseInt(m[1], 10), end: parseInt(m[2], 10) };
      m = s.match(/第\s*([一二三四五六七八九十]{1,3})\s*大?节/);
      if (m) { var n1 = cnNum(m[1]); if (!isNaN(n1)) return { start: n1, end: n1 }; }
      m = s.match(/^([一二三四五六七八九十]{1,3})\s*大?节$/);
      if (m) { var n2 = cnNum(m[1]); if (!isNaN(n2)) return { start: n2, end: n2 }; }
    }
    return null;
  }

  function toMinutes(hhmm) {
    var m = String(hhmm || '').match(/^(\d{1,2}):(\d{2})$/);
    if (!m) return null;
    return parseInt(m[1], 10) * 60 + parseInt(m[2], 10);
  }

  function fromMinutes(min) {
    var v = ((min % 1440) + 1440) % 1440;
    return pad2(Math.floor(v / 60)) + ':' + pad2(v % 60);
  }

  function addMinutes(hhmm, delta) {
    var m = toMinutes(hhmm);
    if (m === null) return hhmm;
    return fromMinutes(m + delta);
  }

  function periodOf(hhmm) {
    var m = toMinutes(hhmm);
    if (m === null) return 'am';
    var h = Math.floor(m / 60);
    if (h < 12) return 'am';
    if (h < 18) return 'pm';
    return 'night';
  }

  /* 页面作息表（可选）→ {1:{start,end}, 2:{...}} */
  function parseScheduleTable(doc) {
    if (!doc || !doc.querySelector) return null;
    var sels = CONFIG.selectors.scheduleTables;
    for (var i = 0; i < sels.length; i++) {
      var t = null;
      try { t = doc.querySelector(sels[i]); } catch (e) { t = null; }
      if (!t || !t.rows) continue;
      var out = {}, hit = 0;
      for (var r = 0; r < t.rows.length; r++) {
        var txt = norm(t.rows[r].textContent || '');
        var mSlot = txt.match(/(?:第)?\s*(\d{1,2})\s*节/);
        var mTime = txt.match(/(\d{1,2})\s*[:：]\s*(\d{2})\s*[-~—–至到]\s*(\d{1,2})\s*[:：]\s*(\d{2})/);
        if (mSlot && mTime) {
          out[parseInt(mSlot[1], 10)] = {
            start: pad2(mTime[1]) + ':' + mTime[2],
            end: pad2(mTime[3]) + ':' + mTime[4]
          };
          hit++;
        }
      }
      if (hit >= 4) return out;
    }
    return null;
  }

  /* 生成 timeSlots，保证 index 从 1 连续递增 */
  function buildTimeSlots(pageMap, maxSlot) {
    var tpl = CONFIG.slotTemplate;
    var n = Math.max(maxSlot || 0, tpl.length, 12);
    if (n > 20) n = 20;
    var list = [];
    for (var i = 1; i <= n; i++) {
      var t = (pageMap && pageMap[i]) ? pageMap[i] : null;
      if (!t && tpl[i - 1]) t = { start: tpl[i - 1][0], end: tpl[i - 1][1] };
      if (!t) {
        var prevEnd = list.length ? list[list.length - 1].end : '08:00';
        t = { start: addMinutes(prevEnd, 10), end: addMinutes(prevEnd, 55) };
      }
      list.push({
        index: i,
        name: '第' + i + '节',
        start: t.start,
        end: t.end,
        period: periodOf(t.start)
      });
    }
    return list;
  }

  /* ============================================================================
   * 4. 表格 → 语义网格（Mapper 的活，放在 JS 里做是为了原生少写一遍 DOM 逻辑）
   * ==========================================================================*/
  /* 把 table 展开成"行列矩阵"，正确处理 rowspan / colspan */
  function buildMatrix(table) {
    var rows = table.rows || [];
    var matrix = [];
    var r, c;
    for (r = 0; r < rows.length; r++) {
      var cells = rows[r].cells || [];
      if (!matrix[r]) matrix[r] = [];
      c = 0;
      for (var i = 0; i < cells.length; i++) {
        var cell = cells[i];
        var guard = 0;
        while (matrix[r][c] && guard++ < 200) c++;
        var rs = parseInt(cell.rowSpan, 10);
        var cs = parseInt(cell.colSpan, 10);
        if (!rs || rs < 1) rs = 1;
        if (!cs || cs < 1) cs = 1;
        if (r + rs > rows.length) rs = rows.length - r;

        var info = {
          html: cell.innerHTML || '',
          text: norm(cell.textContent || ''),
          r0: r, c0: c, rowSpan: rs, colSpan: cs, isOrigin: true
        };
        for (var dr = 0; dr < rs; dr++) {
          if (!matrix[r + dr]) matrix[r + dr] = [];
          for (var dc = 0; dc < cs; dc++) {
            matrix[r + dr][c + dc] = (dr === 0 && dc === 0) ? info : { origin: info, isOrigin: false, text: info.text };
          }
        }
        c += cs;
      }
    }
    return matrix;
  }

  /* 识别规则统一走 CONFIG.rules，便于热改 */
  function matchDay(text) {
    var m = norm(text).match(CONFIG.rules.dayHeader);
    if (!m) return 0;
    return CONFIG.rules.dayAlias[m[1]] || 0;
  }

  function detectDayColumns(matrix) {
    var best = { row: -1, map: {}, count: 0 };
    var limit = Math.min(matrix.length, 6);
    for (var r = 0; r < limit; r++) {
      if (!matrix[r]) continue;
      var map = {}, count = 0;
      for (var c = 0; c < matrix[r].length; c++) {
        var cell = matrix[r][c];
        if (!cell || !cell.isOrigin) continue;
        var d = matchDay(cell.text);
        if (d) { map[c] = d; count++; }
      }
      if (count > best.count) best = { row: r, map: map, count: count };
    }
    if (best.count < 2) return null;

    /* 表头可能是 colspan 合并的，把覆盖的列都补上 */
    var expanded = {};
    for (var key in best.map) {
      if (!best.map.hasOwnProperty(key)) continue;
      var ci = parseInt(key, 10);
      var hc = matrix[best.row][ci];
      var span = (hc && hc.colSpan) ? hc.colSpan : 1;
      for (var k = 0; k < span; k++) expanded[ci + k] = best.map[key];
    }
    best.map = expanded;
    return best;
  }

  function detectTransposed(matrix) {
    var bestCol = 0, bestCount = 0;
    var rowsLimit = Math.min(matrix.length, 30);
    for (var c = 0; c < 3; c++) {
      var count = 0;
      for (var r = 0; r < rowsLimit; r++) {
        var cell = matrix[r] && matrix[r][c];
        if (cell && cell.isOrigin && matchDay(cell.text)) count++;
      }
      if (count > bestCount) { bestCount = count; bestCol = c; }
    }
    return bestCount >= 3;
  }

  function transposeMatrix(m) {
    var rows = m.length, cols = 0, r, c;
    for (r = 0; r < rows; r++) cols = Math.max(cols, m[r] ? m[r].length : 0);
    var out = [];
    for (c = 0; c < cols; c++) {
      out[c] = [];
      for (r = 0; r < rows; r++) {
        var cell = m[r] ? m[r][c] : null;
        if (!cell) continue;
        if (cell.isOrigin) {
          out[c][r] = {
            html: cell.html, text: cell.text, isOrigin: true,
            r0: cell.c0, c0: cell.r0,
            rowSpan: cell.colSpan, colSpan: cell.rowSpan
          };
        } else {
          out[c][r] = { isOrigin: false, text: cell.text };
        }
      }
    }
    return out;
  }

  /* 每一行对应哪几节：返回 {slotByRow:{r:{start,end,inferred?}}, bodyRows:[...]} */
  function collectSlotRows(matrix, headerRow, firstDayCol) {
    var slotByRow = {}, cursor = 0;
    for (var r = headerRow + 1; r < matrix.length; r++) {
      var row = matrix[r];
      if (!row) continue;
      var label = '', found = null;
      for (var c = 0; c < firstDayCol && c < row.length; c++) {
        var cell = row[c];
        if (!cell || !cell.isOrigin || !cell.html) continue;
        var lines = htmlToLines(cell.html);
        for (var i = 0; i < lines.length; i++) {
          var p = parseSlot(lines[i]);
          if (p && !p.noon) { found = p; label = lines[i]; break; }
          if (p && p.noon) { label = lines[i]; break; }
        }
        if (found || CONFIG.rules.noonRow.test(label)) break;
      }

      if (label && CONFIG.rules.noonRow.test(label)) {
        slotByRow[r] = null;   /* 分隔行，不占节次 */
        continue;
      }
      if (found) {
        cursor = found.end;
        slotByRow[r] = { start: found.start, end: found.end };
      } else {
        cursor = cursor + 1;
        slotByRow[r] = { start: cursor, end: cursor, inferred: true };
      }
    }
    return slotByRow;
  }

  /* ============================================================================
   * 5. 单元格 → 课程条目
   * ==========================================================================*/
  /* 地点 / 教师标签正则来自 CONFIG.rules */

  function looksLikeName(line) {
    var s = norm(line);
    if (s.length < 2 || s.length > 40) return false;
    if (weekInfo(s).ok || isWeekLine(s)) return false;
    if (CONFIG.rules.location.test(s)) return false;
    if (CONFIG.rules.teacherLabel.test(s)) return false;
    if (/^[\d\s.,:：\-]+$/.test(s)) return false;
    return /[\u4e00-\u9fa5A-Za-z]/.test(s);
  }

  function isTeacherLike(line, nameTaken) {
    var s = norm(line);
    if (s.length > 30) return false;
    if (CONFIG.rules.teacherLabel.test(s)) return true;
    if (/老师$/.test(s)) return true;
    if (!nameTaken) return false;
    if (!/^[\u4e00-\u9fa5]{2,4}([、,，][\u4e00-\u9fa5]{2,4})*$/.test(s)) return false;
    if (CONFIG.rules.location.test(s)) return false;
    if (isWeekLine(s)) return false;
    return true;
  }

  /* 一格多课的第 2 道保险：按"周次行"切分（页面上常是 名称/教师/周次/地点 循环） */
  function splitByWeekBoundary(lines) {
    var idx = [], i;
    for (i = 0; i < lines.length; i++) {
      if (isWeekLine(lines[i])) idx.push(i);
    }
    if (idx.length < 2) return [lines];

    var cuts = [0];
    for (var k = 0; k + 1 < idx.length; k++) {
      var from = idx[k] + 1, to = idx[k + 1];
      for (var j = from; j < to; j++) {
        if (looksLikeName(lines[j]) && (to - j) <= 3) { cuts.push(j); break; }
      }
    }
    if (cuts.length < 2) return [lines];
    cuts.push(lines.length);

    var out = [];
    for (var c = 0; c + 1 < cuts.length; c++) {
      var seg = lines.slice(cuts[c], cuts[c + 1]);
      if (seg.length) out.push(seg);
    }
    return out;
  }

  function splitBlocks(lines) {
    var blocks = [], cur = [], i;
    for (i = 0; i < lines.length; i++) {
      if (isSeparator(lines[i])) {
        if (cur.length) { blocks.push(cur); cur = []; }
        continue;
      }
      cur.push(lines[i]);
    }
    if (cur.length) blocks.push(cur);

    var out = [];
    for (var b = 0; b < blocks.length; b++) {
      var parts = splitByWeekBoundary(blocks[b]);
      for (var p = 0; p < parts.length; p++) out.push(parts[p]);
    }
    return out;
  }

  /* 把一个文本块解析成一门课 */
  function parseCourseLines(lines) {
    var name = '', teacher = '', location = '', weekText = '', note = '', credit = null, courseType = null;
    var unknown = [];

    for (var i = 0; i < lines.length; i++) {
      var line = lines[i];

      /* 1) 带标签的行优先处理 */
      var mLabel = line.match(CONFIG.rules.fieldLabel);
      if (mLabel) {
        var k = mLabel[1], v = norm(mLabel[2]);
        if (/课程|科目/.test(k)) { if (!name) name = v; }
        else if (/教师|老师/.test(k)) { if (!teacher) teacher = v; }
        else if (/地点|教室/.test(k)) { if (!location) location = v; }
        else { if (!weekText) weekText = v; }
        continue;
      }

      /* 2) 周次行 */
      if (isWeekLine(line)) {
        if (!weekText) weekText = line;
        /* 同一行里可能"课名 1-16周"混排 */
        var rest = norm(line.replace(/(?:第)?\s*[\d,，、\-~—–至到\s]+周\s*(?:[（(]\s*单?\s*双?\s*[)）])?/, ' '));
        if (rest && rest.length >= 2 && !name && looksLikeName(rest)) name = rest;
        continue;
      }

      /* 3) 学分 / 课程性质，顺手记一下，读不到不影响 */
      var mCredit = line.match(/(\d+(?:\.\d+)?)\s*学分/);
      if (mCredit && credit === null) credit = parseFloat(mCredit[1]);
      if (!courseType && /^(必修|选修|限选|任选|公选)$/.test(line)) courseType = line;

      /* 4) 地点 */
      if (!location && line.length <= 30 && CONFIG.rules.location.test(line) && !/^\d/.test(line)) {
        location = line; continue;
      }

      /* 5) 教师 */
      if (!teacher && isTeacherLike(line, !!name)) {
        teacher = line.replace(/^(教师|老师|任课教师|授课教师)\s*[:：]\s*/, '');
        continue;
      }

      /* 6) 课名 */
      if (!name) { name = line; continue; }

      unknown.push(line);
    }

    /* 课名里带教师："高等数学A(张三)" */
    if (name && !teacher) {
      var mParen = name.match(/^(.{2,30}?)\s*[（(]\s*([\u4e00-\u9fa5]{2,4}(?:[、,，][\u4e00-\u9fa5]{2,4})*)\s*[)）]$/);
      if (mParen && !CONFIG.rules.location.test(mParen[2])) {
        name = norm(mParen[1]);
        teacher = norm(mParen[2]);
      }
    }

    if (unknown.length) note = unknown.join(' / ');
    if (!name) return null;

    return {
      name: name,
      teacher: teacher || '',
      location: location || '',
      weekText: weekText,
      note: note || '',
      credit: (credit !== null && !isNaN(credit)) ? credit : null,
      courseType: courseType
    };
  }

  /* ============================================================================
   * 6. 解析主流程
   * ==========================================================================*/
  function scoreTable(table, doc) {
    if (!table || !table.rows || table.rows.length < 3) return -1;
    var dayHits = 0, textLen = 0;
    var rows = Math.min(table.rows.length, 6);
    for (var r = 0; r < rows; r++) {
      var cells = table.rows[r].cells || [];
      for (var c = 0; c < cells.length; c++) {
        if (matchDay(cells[c].textContent || '')) dayHits++;
      }
    }
    try { textLen = (table.textContent || '').length; } catch (e) { textLen = 0; }
    if (dayHits < 3) return -1;
    return dayHits * 10 + Math.min(table.rows.length, 30) + (textLen > 200 ? 5 : 0);
  }

  /* 按配置的选择器顺序找课表；都不中则扫描全表打分 */
  function findTable(doc) {
    if (!doc) return null;
    var sels = CONFIG.selectors.tables;
    var i, list, j;
    for (i = 0; i < sels.length; i++) {
      try { list = doc.querySelectorAll(sels[i]); } catch (e) { continue; }
      for (j = 0; j < list.length; j++) {
        if (scoreTable(list[j], doc) > 0) return { table: list[j], selector: sels[i] };
      }
    }
    var all = null;
    try { all = doc.getElementsByTagName('table'); } catch (e) { all = null; }
    if (!all) return null;
    var best = null, bestScore = 0;
    for (i = 0; i < all.length; i++) {
      var s = scoreTable(all[i], doc);
      if (s > bestScore) { bestScore = s; best = all[i]; }
    }
    return best ? { table: best, selector: 'table(auto)' } : null;
  }

  /* 解析一张表，返回 {courses:[], cells:[], maxSlot:n, days:{}} */
  function parseTable(table, warnings) {
    var matrix = buildMatrix(table);
    var transposed = detectTransposed(matrix);
    if (transposed) matrix = transposeMatrix(matrix);

    var hdr = detectDayColumns(matrix);
    if (!hdr) return null;

    var colCount = 0;
    for (var rr = 0; rr < matrix.length; rr++) {
      if (matrix[rr] && matrix[rr].length > colCount) colCount = matrix[rr].length;
    }

    var firstDayCol = 999, key;
    for (key in hdr.map) {
      if (!hdr.map.hasOwnProperty(key)) continue;
      var ci = parseInt(key, 10);
      if (ci < firstDayCol) firstDayCol = ci;
    }
    if (firstDayCol === 999) return null;

    var slotByRow = collectSlotRows(matrix, hdr.row, firstDayCol);

    var courses = [], cells = [], maxSlot = 0;
    var nameMissing = 0, weekMissing = 0, slotInferred = 0;

    for (var r = hdr.row + 1; r < matrix.length && courses.length < CONFIG.limit.maxCourses; r++) {
      var slot = slotByRow[r];
      if (!slot) continue;
      var row = matrix[r];
      if (!row) continue;
      if (slot.inferred) slotInferred++;

      for (var c = firstDayCol; c < row.length; c++) {
        var cell = row[c];
        if (!cell || !cell.isOrigin || !cell.html) continue;
        var day = hdr.map[c];
        if (!day) continue;

        var lines = htmlToLines(cell.html);
        if (!lines.length) continue;

        var lastR = Math.min(r + (cell.rowSpan || 1) - 1, matrix.length - 1);
        var endSlot = slot.end;
        if (lastR > r && slotByRow[lastR]) endSlot = slotByRow[lastR].end;
        if (endSlot < slot.start) endSlot = slot.start;
        if (endSlot > maxSlot) maxSlot = endSlot;

        cells.push({
          r: r, c: c, r0: cell.r0, c0: cell.c0,
          rowSpan: cell.rowSpan, colSpan: cell.colSpan,
          day: day, startSlot: slot.start, endSlot: endSlot,
          text: norm(cell.text).slice(0, CONFIG.limit.maxCellText)
        });

        var blocks = splitBlocks(lines);
        for (var b = 0; b < blocks.length; b++) {
          var parsed = parseCourseLines(blocks[b]);
          if (!parsed) continue;

          var wi = weekInfo(parsed.weekText);
          if (!parsed.name) { nameMissing++; continue; }
          if (!wi.ok) weekMissing++;

          courses.push({
            name: parsed.name,
            teacher: parsed.teacher || null,
            location: parsed.location || null,
            credit: parsed.credit,
            courseType: parsed.courseType,
            note: parsed.note || null,
            dayOfWeek: day,
            startSlot: slot.start,
            endSlot: endSlot,
            weeks: wi.weeks,
            weekParity: wi.parity,
            rawWeekText: parsed.weekText || '',
            lines: blocks[b]
          });
        }
      }
    }

    if (nameMissing > 0) pushWarn(warnings, 'NAME_MISSING', '有 ' + nameMissing + ' 个单元格无法识别课程名称');
    if (weekMissing > 0) pushWarn(warnings, 'WEEK_TEXT_FALLBACK', '有 ' + weekMissing + ' 条课程周次写法未识别，已保留原文');
    if (slotInferred > 0) pushWarn(warnings, 'SLOT_INFERRED', '有 ' + slotInferred + ' 行的节次为推断值，请核对');

    return {
      courses: courses, cells: cells, maxSlot: maxSlot, transposed: transposed,
      rowCount: matrix.length, colCount: colCount, headerRow: hdr.row
    };
  }

  /* ============================================================================
   * 7. 组装成产品规范的 JSON（文档 6.2）
   * ==========================================================================*/
  var PALETTE = ['#4C8DFF', '#F5A623', '#7B61FF', '#2FBF71', '#E5533D', '#00A6B4', '#D96BA0', '#8A8F99'];

  function colorFor(id) {
    var n = parseInt(hash8(id).slice(0, 4), 16) || 0;
    return PALETTE[n % PALETTE.length];
  }

  function termFromPage(doc) {
    var text = '';
    try {
      text = norm(doc.title || '');
      var sels = CONFIG.selectors.termNodes;
      for (var i = 0; i < sels.length; i++) {
        var el = doc.querySelector(sels[i]);
        if (el) text += ' ' + norm(el.textContent || '');
      }
    } catch (e) { /* 读不到就算了 */ }

    var m = text.match(/(\d{4})\s*[-—~至]\s*(\d{4})\s*学年?\s*第?\s*([一二1１])\s*学期/);
    if (!m) m = text.match(/(\d{4})-(\d{4})-([12])(?:\s|$)/);
    if (!m) return { academicYear: null, termNo: null, termName: null };

    var no = m[3] === '一' || m[3] === '1' || m[3] === '１' ? 1 : 2;
    return {
      academicYear: m[1] + '-' + m[2],
      termNo: no,
      termName: m[1] + '-' + m[2] + '学年' + (no === 1 ? '第一' : '第二') + '学期'
    };
  }

  function guessSystemType(doc) {
    try {
      if (doc.querySelector('#kbtable, table#kbtable, .kbContent')) return 'jwgl_pc';
      if (/Android|iPhone|Mobile/i.test(navigator.userAgent) && doc.querySelector('meta[name="viewport"]')) return 'jwgl_mobile';
    } catch (e) { /* ignore */ }
    return 'custom';
  }

  /* 同一门课的多节课合并（文档 6.2 的 sessions 语义） */
  function groupCourses(list) {
    var byKey = {}, order = [], i;
    for (i = 0; i < list.length; i++) {
      var c = list[i];
      var key = c.name + '\u0001' + (c.teacher || '');
      if (!byKey[key]) { byKey[key] = c; order.push(key); }
      else {
        var t = byKey[key];
        t.sessions = t.sessions.concat(c.sessions);
        t.extra.rawCells = t.extra.rawCells.concat(c.extra.rawCells);
        if (!t.location && c.location) t.location = c.location;
        if (t.credit === null && c.credit !== null) t.credit = c.credit;
      }
    }
    var out = [];
    for (i = 0; i < order.length; i++) out.push(byKey[order[i]]);
    return out;
  }

  function finalizeCourses(rawCourses, termName) {
    var list = [], i, j;
    for (i = 0; i < rawCourses.length; i++) {
      var c = rawCourses[i];
      list.push({
        name: c.name,
        teacher: c.teacher,
        location: c.location,
        campus: null,
        credit: c.credit,
        courseType: c.courseType,
        classGroup: null,
        color: null,
        note: c.note,
        userEdited: false,
        sessions: [{
          dayOfWeek: c.dayOfWeek,
          startSlot: c.startSlot,
          endSlot: c.endSlot,
          weeks: c.weeks,
          weekParity: c.weekParity,
          startTime: null,
          endTime: null,
          teacher: null,
          location: null,
          isMakeup: false,
          rawWeekText: c.rawWeekText || null
        }],
        extra: { rawCells: [c.lines], unknown: {} }
      });
    }

    if (CONFIG.groupSessions) list = groupCourses(list);

    for (i = 0; i < list.length; i++) {
      var course = list[i];
      course.sessions.sort(function (a, b) {
        return (a.dayOfWeek - b.dayOfWeek) || (a.startSlot - b.startSlot);
      });
      /* 同一门课同一时段去重 */
      var seen = {}, uniq = [];
      for (j = 0; j < course.sessions.length; j++) {
        var s = course.sessions[j];
        var k = s.dayOfWeek + '|' + s.startSlot + '|' + s.endSlot + '|' + s.weeks.join(',');
        if (seen[k]) continue;
        seen[k] = 1;
        uniq.push(s);
      }
      course.sessions = uniq;

      var first = course.sessions[0] || { dayOfWeek: 0, startSlot: 0, weeks: [] };
      var seed = (termName || '') + '|' + course.name + '|' + (course.teacher || '') + '|' +
        first.dayOfWeek + '|' + first.startSlot + '|' + first.weeks.join(',');
      course.id = 'c_' + hash8(seed);
      course.color = colorFor(course.id);
      course.schemaVersion = undefined;
      delete course.schemaVersion;

      for (j = 0; j < course.sessions.length; j++) {
        var ss = course.sessions[j];
        ss.sessionId = 's_' + hash8(course.id + '|' + ss.dayOfWeek + '|' + ss.startSlot + '|' +
          ss.endSlot + '|' + ss.weeks.join(','));
      }
    }

    list.sort(function (a, b) {
      var sa = a.sessions[0] || {}, sb = b.sessions[0] || {};
      return (sa.dayOfWeek - sb.dayOfWeek) || (sa.startSlot - sb.startSlot) ||
        (a.name > b.name ? 1 : (a.name < b.name ? -1 : 0));
    });
    return list;
  }

  function attachTimes(courses, timeSlots) {
    var map = {}, i, j;
    for (i = 0; i < timeSlots.length; i++) map[timeSlots[i].index] = timeSlots[i];
    for (i = 0; i < courses.length; i++) {
      for (j = 0; j < courses[i].sessions.length; j++) {
        var s = courses[i].sessions[j];
        var a = map[s.startSlot], b = map[s.endSlot];
        s.startTime = a ? a.start : null;
        s.endTime = b ? b.end : null;
      }
    }
  }

  /* ============================================================================
   * 8. 渲染等待
   * ==========================================================================*/
  function snapshotSignature(doc) {
    if (!doc || !doc.body) return { sig: '0|0|0', textLen: 0 };
    var found = findTable(doc);
    var rows = found ? (found.table.rows ? found.table.rows.length : 0) : 0;
    var textLen = 0;
    try { textLen = (doc.body.textContent || '').length; } catch (e) { textLen = 0; }
    return {
      sig: rows + '|' + (found ? found.selector : '-'),
      textLen: textLen
    };
  }

  function collectDocs() {
    var docs = [{ doc: document, kind: 'main', url: stripQuery(location.href), ok: true }];
    var frames = null;
    try { frames = document.querySelectorAll(CONFIG.selectors.frames); } catch (e) { frames = null; }
    if (!frames) return docs;

    for (var i = 0; i < frames.length; i++) {
      var d = null;
      try { d = frames[i].contentDocument; } catch (e) { d = null; }
      if (d && d.body) {
        var u = '';
        try { u = stripQuery(frames[i].contentWindow.location.href); } catch (e2) { u = ''; }
        docs.push({ doc: d, kind: 'iframe', url: u, ok: true });
      } else {
        docs.push({ doc: null, kind: 'iframe', url: '', ok: false });
      }
    }
    return docs;
  }

  function waitForRender(done) {
    var t0 = now();
    var lastSig = null;
    var stable = 0;

    STATE.timer = setInterval(function () {
      var elapsed = now() - t0;
      var ready = false;

      try {
        var snap = snapshotSignature(document);
        if (snap.sig === lastSig && snap.textLen >= CONFIG.wait.minTextLen) stable++;
        else stable = 0;
        lastSig = snap.sig;

        var hasTable = false;
        var docs = collectDocs();
        for (var i = 0; i < docs.length; i++) {
          if (docs[i].ok && findTable(docs[i].doc)) { hasTable = true; break; }
        }
        ready = hasTable && stable >= CONFIG.wait.stableTimes;
      } catch (e) {
        ready = false;
      }

      if (ready || elapsed >= CONFIG.wait.maxWaitMs) {
        clearInterval(STATE.timer);
        STATE.timer = null;
        done({ ready: ready, elapsedMs: elapsed, timedOut: !ready });
      }
    }, CONFIG.wait.pollMs);
  }

  /* ============================================================================
   * 9. 结果组装 + 体积控制
   * ==========================================================================*/
  function errorResult(code, message) {
    return {
      ok: false,
      extractorVersion: CONFIG.version,
      schemaVersion: CONFIG.schemaVersion,
      error: { code: code, message: message }
    };
  }

  function extractAll(waitInfo) {
    var warnings = [];
    var t0 = now();

    var docs = [];
    try { docs = collectDocs(); } catch (e) { return errorResult('NO_DOCUMENT', '当前页面不可访问，请确认已进入课表页'); }

    var picked = null, tableData = null, pickedDoc = null;

    for (var i = 0; i < docs.length; i++) {
      if (!docs[i].ok) {
        pushWarn(warnings, 'FRAME_SKIPPED', '存在跨域 iframe，无法读取（如需支持请让教务在顶层页面显示课表）');
        continue;
      }
      var found = findTable(docs[i].doc);
      if (!found) continue;
      var data = parseTable(found.table, warnings);
      if (!data || !data.courses.length) continue;
      picked = found; tableData = data; pickedDoc = docs[i].doc;
      break;
    }

    if (!picked) {
      var res = errorResult('NO_TABLE', '没在当前页面找到课表。请确认已进入课表页；也可以手动添加课程。');
      res.extractorVersion = CONFIG.version;
      return res;
    }

    if (waitInfo && waitInfo.timedOut) {
      pushWarn(warnings, 'RENDER_TIMEOUT', '等待渲染超时（' + Math.round((waitInfo.elapsedMs || 0) / 1000) + 's），结果可能不完整');
    }

    /* timeSlots */
    var pageSlots = null;
    try { pageSlots = parseScheduleTable(pickedDoc); } catch (e) { pageSlots = null; }
    var timeSlots = buildTimeSlots(pageSlots, tableData.maxSlot);

    /* courses */
    var term = termFromPage(pickedDoc);
    var termName = term.termName || ('默认学期' + new Date().getFullYear());
    var courses = finalizeCourses(tableData.courses, termName);
    attachTimes(courses, timeSlots);

    /* 置信度：从 0.98 往下扣 */
    var penalty = 0;
    for (var w = 0; w < warnings.length; w++) {
      if (warnings[w].code === 'NAME_MISSING') penalty += 0.12;
      else if (warnings[w].code === 'WEEK_TEXT_FALLBACK') penalty += 0.10;
      else if (warnings[w].code === 'SLOT_INFERRED') penalty += 0.08;
      else if (warnings[w].code === 'RENDER_TIMEOUT') penalty += 0.05;
      else if (warnings[w].code === 'FRAME_SKIPPED') penalty += 0.03;
    }
    var confidence = Math.max(0.1, Math.min(1, 0.98 - penalty));
    confidence = Math.round(confidence * 100) / 100;

    if (!term.termName) pushWarn(warnings, 'TERM_UNKNOWN', '未识别到学年学期，请选择或填写当前学期');

    var payload = {
      schemaVersion: CONFIG.schemaVersion,
      meta: {
        source: {
          schoolId: null,
          schoolName: null,
          systemType: guessSystemType(pickedDoc),
          entryUrl: null,
          finalUrl: stripQuery(location.href),
          userAgent: navigator.userAgent,
          capturedAt: isoNow(),
          extractorVersion: CONFIG.version,
          parserVersion: CONFIG.version
        },
        term: {
          academicYear: term.academicYear,
          termNo: term.termNo,
          termName: term.termName,
          startDate: null,
          totalWeeks: parseInt(CONFIG.totalWeeks, 10) || 20,
          timezone: 'Asia/Shanghai'
        },
        confidence: confidence,
        strategy: tableData.transposed ? 'table_grid_transposed' : 'table_grid_v2',
        warnings: warnings
      },
      timeSlots: timeSlots,
      courses: courses
    };

    var result = {
      ok: true,
      extractorVersion: CONFIG.version,
      schemaVersion: CONFIG.schemaVersion,
      elapsedMs: now() - t0,
      waitMs: waitInfo ? waitInfo.elapsedMs : 0,
      raw: {
        tableSelector: picked.selector,
        rowCount: tableData.rowCount,
        colCount: tableData.colCount,
        headerRow: tableData.headerRow,
        cells: tableData.cells,
        truncated: false
      },
      payload: CONFIG.emitParsedCourses ? payload : null
    };

    var maxC = 0;
    for (var q = 0; q < tableData.cells.length; q++) {
      if (tableData.cells[q].c0 > maxC) maxC = tableData.cells[q].c0;
    }
    if (!CONFIG.emitParsedCourses) result.raw.colCount = maxC + 1;

    if (!CONFIG.emitParsedCourses) {
      result.raw.courses = tableData.courses;  /* 严格分层时给原生留足原始素材 */
      result.meta = payload.meta;
      result.timeSlots = timeSlots;
    }

    return limitSize(result);
  }

  /* 超过 512KB 就先丢快照、再截断课程，绝不把 WebView 撑爆 */
  function limitSize(result) {
    var json = safeStringify(result);
    if (json.length <= CONFIG.maxBytes) return result;

    if (result.raw && result.raw.cells) {
      result.raw.cells = [];
      result.raw.truncated = true;
    }
    json = safeStringify(result);
    if (json.length <= CONFIG.maxBytes) {
      if (result.payload) pushWarn(result.payload.meta.warnings, 'SIZE_TRUNCATED', '原始快照过大已丢弃，仅保留解析结果');
      return result;
    }

    if (result.payload && result.payload.courses && result.payload.courses.length > 1) {
      var ratio = CONFIG.maxBytes / json.length;
      var keep = Math.max(1, Math.floor(result.payload.courses.length * ratio * 0.9));
      result.payload.courses = result.payload.courses.slice(0, keep);
      pushWarn(result.payload.meta.warnings, 'SIZE_TRUNCATED', '课程条目过多，已截断为前 ' + keep + ' 条');
    }
    return result;
  }

  /* ============================================================================
   * 10. 对外 API
   * ==========================================================================*/
  function start(cbName) {
    if (STATE.running) return 'PENDING';
    STATE.running = true;
    STATE.result = '';

    waitForRender(function (info) {
      var out;
      try {
        out = extractAll(info);
      } catch (e) {
        out = errorResult('INTERNAL_ERROR', '解析脚本异常：' + (e && e.message ? e.message : String(e)));
      }
      var json = safeStringify(out);
      STATE.result = json;
      STATE.running = false;
      if (cbName && typeof root[cbName] === 'function') {
        try { root[cbName](json); } catch (e2) { /* 忽略回调异常 */ }
      }
    });
    return 'PENDING';
  }

  function poll() { return STATE.result || ''; }

  function runNow() {
    var out;
    try {
      out = extractAll({ ready: true, elapsedMs: 0, timedOut: false });
    } catch (e) {
      out = errorResult('INTERNAL_ERROR', '解析脚本异常：' + (e && e.message ? e.message : String(e)));
    }
    return safeStringify(out);
  }

  function abort() {
    if (STATE.timer) { clearInterval(STATE.timer); STATE.timer = null; }
    STATE.running = false;
  }

  var API = {
    version: CONFIG.version,
    schemaVersion: CONFIG.schemaVersion,
    start: start,
    poll: poll,
    runNow: runNow,
    abort: abort,
    config: function (patch) { mergeConfig(CONFIG, patch || {}); return CONFIG; },
    utils: {
      parseWeeks: weekInfo,
      weeksToText: weeksToText,
      parseSlot: parseSlot,
      buildTimeSlots: buildTimeSlots,
      weekIndexFromDate: weekIndexFromDate,
      hash8: hash8
    },
    /* 仅用于单元测试 / 现场排错，业务代码不要依赖 */
    __internals: {
      buildMatrix: buildMatrix,
      parseTable: parseTable,
      findTable: findTable,
      splitBlocks: splitBlocks,
      parseCourseLines: parseCourseLines
    }
  };

  root.KBExtractor = API;

})(typeof window !== 'undefined' ? window : this);
