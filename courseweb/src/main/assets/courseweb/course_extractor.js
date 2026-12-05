/* ============================================================================
 * course_extractor.js —— 只读 DOM 采集器（ES5，兼容旧 WebView 内核）
 *
 * 调用方式（由 Kotlin 侧 JsBridge.runAsset 拼接，本文件不单独执行）：
 *   (function(){ var __CW_OPTS = {"maxBytes":524288}; <本文件全文>
 *              return __cwExtract(__CW_OPTS); })()
 *
 * 铁律（对应方案 S-14 / S-15 / S-16 / S-17 / S-18）：
 *   1. 只读 DOM：不写 innerHTML、不改表单、不点击按钮、不滚动页面
 *   2. 绝不发起 XHR / fetch / WebSocket / Image 打点
 *   3. 只用 ES5 语法：var / function / for，不用 let、const、箭头函数、async、可选链、模板字符串
 *   4. 输出体量有上限（maxBytes），超限截断并置 truncated = true，避免 OOM 与主线程卡死
 *   5. 输出带 extractorVersion，便于按版本定位解析问题
 *
 * 输出的是「原始快照」，不是课程 JSON —— 语义解析在 Kotlin 侧完成。
 * ========================================================================== */

var CW_EXTRACTOR_VERSION = '1.0.0';

/**
 * 把任意节点压成一行文本。
 * 用 innerText 优先（更接近用户看到的），退化到 textContent。
 */
function __cwText(el) {
    if (!el) return '';
    var s = (typeof el.innerText === 'string') ? el.innerText : (el.textContent || '');
    s = String(s).replace(/\u00a0/g, ' ');
    s = s.replace(/[\r\n\t]+/g, ' ');
    s = s.replace(/\s{2,}/g, ' ');
    s = s.replace(/^\s+|\s+$/g, '');
    return s;
}

/**
 * 角色嗅探：识别「教师端 / 管理端」页面。
 * 只做提示，真正的拒绝逻辑在 Kotlin 侧（refuseNonStudentRole）。
 * 依据 S-40：识别到非学生视角时拒绝提取。
 */
function __cwRoleHint(doc) {
    var body = doc && doc.body;
    if (!body) return 'unknown';
    var text = String(body.innerText || body.textContent || '');
    if (!text) return 'unknown';
    var teacherLike = /成绩录入|教学班管理|我的教学班|教师个人|授课任务|监考安排/.test(text);
    var studentLike = /我的课表|学生课表|本学期课表|课表查询|选课结果/.test(text);
    if (teacherLike && !studentLike) return 'teacher';
    if (studentLike) return 'student';
    return 'unknown';
}

/** 采集所有 <table>：保留 rowSpan / colSpan，供 Kotlin 侧还原语义网格 */
function __cwCollectTables(doc, out, budget) {
    var tables = doc.getElementsByTagName('table');
    var t, r, c;
    for (t = 0; t < tables.length; t++) {
        if (budget.exhausted) { out.truncated = true; return; }
        var table = tables[t];
        var rows = table.rows;
        if (!rows || rows.length === 0) continue;
        // 过滤掉只有 1 行的布局表格（教务页面里大量存在，纯噪声）
        if (rows.length < 2) continue;

        var item = {
            index: out.tables.length,
            id: table.id || '',
            className: String(table.className || ''),
            caption: '',
            rowCount: rows.length,
            rows: []
        };
        var caps = table.getElementsByTagName('caption');
        if (caps.length > 0) item.caption = __cwText(caps[0]);

        for (r = 0; r < rows.length; r++) {
            if (budget.exhausted) { out.truncated = true; break; }
            var cells = rows[r].cells;
            if (!cells || cells.length === 0) continue;
            var rowOut = [];
            for (c = 0; c < cells.length; c++) {
                var cell = cells[c];
                var text = __cwText(cell);
                var isHeader = String(cell.tagName || '').toLowerCase() === 'th';
                rowOut.push({
                    text: text,
                    rowSpan: cell.rowSpan || 1,
                    colSpan: cell.colSpan || 1,
                    header: isHeader
                });
                budget.bytes += text.length + 48;
                if (budget.bytes > budget.max) { budget.exhausted = true; out.truncated = true; break; }
            }
            item.rows.push(rowOut);
        }
        if (item.rows.length > 0) out.tables.push(item);
        // 一个页面最多 12 张表，再多基本是噪声
        if (out.tables.length >= 12) { out.truncated = true; return; }
    }
}

/**
 * 采集 div 栅格型课表（很多新版教务不用 table）。
 * 只取「子节点 ≥ 4 个」的候选容器，避免把导航栏也收进来。
 */
var __CW_GRID_SELECTOR = '[class*="timetable"],[class*="time-table"],[id*="timetable"],' +
    '[class*="schedule"],[id*="schedule"],[class*="kbtable"],[class*="course-table"],' +
    '[class*="courseTable"],[class*="week-table"]';

function __cwCollectGrids(doc, out, budget) {
    var nodes;
    try {
        nodes = doc.querySelectorAll(__CW_GRID_SELECTOR);
    } catch (e) {
        return; // 旧内核不支持属性包含选择器时直接放弃，不影响 table 采集
    }
    var i, j;
    for (i = 0; i < nodes.length; i++) {
        if (budget.exhausted) { out.truncated = true; return; }
        if (out.gridCandidates.length >= 20) { out.truncated = true; return; }
        var node = nodes[i];
        var children = node.children;
        if (!children || children.length < 4) continue;

        var items = [];
        for (j = 0; j < children.length; j++) {
            if (budget.exhausted) { out.truncated = true; break; }
            var child = children[j];
            var text = __cwText(child);
            if (!text) continue;
            items.push({
                className: String(child.className || ''),
                text: text,
                title: (child.getAttribute ? String(child.getAttribute('title') || '') : '')
            });
            budget.bytes += text.length + 32;
            if (budget.bytes > budget.max) { budget.exhausted = true; out.truncated = true; break; }
        }
        if (items.length > 0) {
            out.gridCandidates.push({
                index: out.gridCandidates.length,
                id: node.id || '',
                className: String(node.className || ''),
                itemCount: items.length,
                items: items
            });
        }
    }
}

/** 采集单个 document：表格 + 栅格 + 角色提示 */
function __cwCollect(doc, out, budget, depth) {
    if (!doc || budget.exhausted) return;
    if (depth === 0) {
        out.roleHint = __cwRoleHint(doc);
        out.title = String(doc.title || '');
        out.readyState = String(doc.readyState || '');
    }
    __cwCollectTables(doc, out, budget);
    __cwCollectGrids(doc, out, budget);
}

/**
 * 入口函数。
 * @param {Object} opts { maxBytes: number }
 * @return {Object} 会被 WebView 自动序列化成 JSON 交给 evaluateJavascript 回调
 */
function __cwExtract(opts) {
    opts = opts || {};
    var maxBytes = opts.maxBytes || 524288;

    var out = {
        extractorVersion: CW_EXTRACTOR_VERSION,
        capturedAt: new Date().toISOString(),
        pageUrl: String(location.href || ''),   // 仅在本机内存中流转，禁止写日志
        title: String(document.title || ''),
        readyState: String(document.readyState || ''),
        roleHint: 'unknown',
        tables: [],
        gridCandidates: [],
        frameErrors: [],
        truncated: false,
        bytes: 0
    };
    var budget = { bytes: 0, max: maxBytes, exhausted: false };

    __cwCollect(document, out, budget, 0);

    // 同源 iframe：很多教务把课表放在 iframe 里
    var frames = document.getElementsByTagName('iframe');
    var i;
    for (i = 0; i < frames.length; i++) {
        if (budget.exhausted) { out.truncated = true; break; }
        try {
            var childDoc = frames[i].contentDocument;
            if (childDoc && childDoc.body) {
                __cwCollect(childDoc, out, budget, 1);
            } else {
                // 跨域 iframe 无法读取 DOM，按方案 3.4 明确告知「不支持」而不是静默失败
                out.frameErrors.push('cross_origin_frame');
            }
        } catch (e) {
            out.frameErrors.push('frame_access_denied');
        }
    }

    out.bytes = budget.bytes;
    return out;
}
