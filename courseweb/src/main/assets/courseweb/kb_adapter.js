/* ============================================================================
 * kb_adapter.js —— 适配层（B 容器契约 ⇄ C 提取脚本）
 *
 * 【整合对接点 ⓪】就是这一层：C 的 payload 在这里被包成容器认得的形状，
 * 两侧脚本一行都不用改（对应整合任务第 1 条「格式不匹配优先做转换」）。
 *
 * 作用：把 kb_extractor.js（C 模块）的输出，包装成 CourseWebView 认得的形状。
 *       左侧脚本、右侧容器都保持原样，只在中间做一次结构转换。
 *
 * 执行方式（由 JsBridge.runAssets 拼接，本文件不单独执行）：
 *   (function(){ var __CW_OPTS = {"maxBytes":524288,"totalWeeks":20};
 *              <kb_extractor.js 全文>      ← C 模块，逐字节原样放在这里
 *              <本文件全文>
 *              return __cwExtract(__CW_OPTS); })()
 *
 * 为什么需要这一层：
 *   · B 容器认定「页面里有没有课表」靠 tables / gridCandidates 的数量，
 *     并且只把 obj.toString() 往上传；
 *   · C 脚本输出的是 { ok, raw, payload }，课程在 payload.courses 里。
 *   直接把 C 塞进去会被判成「没找到课表」（结构不同，不是数据不同）。
 *   所以本层补两个 B 需要的字段：tables（计数契约）与 roleHint（S-40 角色闸门）。
 *
 * 铁律（与 B/C 一致）：只读 DOM，不发请求，不改页面，ES5 语法。
 * ========================================================================== */

var KB_ADAPTER_VERSION = '1.0.0';

/**
 * 角色嗅探（S-40）。规则与 course_extractor.js 的 __cwRoleHint 保持一致，
 * 之所以复制一份，是因为接入后容器执行的是 C 脚本，B 自带的那份不会进同一个 IIFE。
 * 只做关键词判断，读不到就返回 unknown（不误杀学生页面）。
 */
function __kbRoleHint() {
    var body = document && document.body;
    if (!body) return 'unknown';
    var text = String(body.innerText || body.textContent || '');
    if (!text) return 'unknown';
    var teacherLike = /成绩录入|教学班管理|我的教学班|教师个人|授课任务|监考安排/.test(text);
    var studentLike = /我的课表|学生课表|本学期课表|课表查询|选课结果/.test(text);
    if (teacherLike && !studentLike) return 'teacher';
    if (studentLike) return 'student';
    return 'unknown';
}

/** 失败 / 空结果：tables 与 gridCandidates 留空，容器会走 onImportEmpty 分支 */
function __kbEmpty(code, message) {
    return {
        extractorVersion: KB_ADAPTER_VERSION,
        capturedAt: null,
        title: String((document && document.title) || ''),
        roleHint: __kbRoleHint(),
        tables: [],
        gridCandidates: [],
        frameErrors: [],
        truncated: false,
        bytes: 0,
        kb: { ok: false, error: { code: code, message: message } },
        payload: null
    };
}

/**
 * 入口函数：名字、签名与 B 容器的 runAsset(entryFunction) 对齐。
 * @param {Object} opts { maxBytes, totalWeeks, ... } 由 CourseWebViewConfig.extractorOptions 透传
 * @return {Object} 会被 WebView 序列化成 JSON 交给 evaluateJavascript 回调
 */
function __cwExtract(opts) {
    opts = opts || {};
    var maxBytes = opts.maxBytes || 524288;

    var api = (typeof window !== 'undefined') ? window.KBExtractor : null;
    if (!api || typeof api.runNow !== 'function') {
        return __kbEmpty('KB_NOT_LOADED', '提取脚本未注入，请检查 assets 是否打包进 APK');
    }

    /* 配置透传：只认白名单键，避免把任意对象灌进脚本配置 */
    var patch = { maxBytes: maxBytes, emitParsedCourses: true };
    if (opts.totalWeeks) patch.totalWeeks = parseInt(opts.totalWeeks, 10) || 20;
    try { api.config(patch); } catch (e) { /* 配置失败不阻断抓取，用脚本默认值 */ }

    var text = '';
    try {
        /* runNow：同步抓取，返回值是 JSON 字符串（脚本内部已按 maxBytes 做过截断） */
        text = api.runNow();
    } catch (e) {
        return __kbEmpty('KB_EXCEPTION', '提取脚本执行异常');
    }

    var res = null;
    try { res = JSON.parse(text); } catch (e2) { res = null; }
    if (!res) return __kbEmpty('KB_BAD_JSON', '提取脚本返回的不是合法 JSON');

    if (!res.ok) {
        var err = res.error || {};
        /* 把 C 的错误码原样带出去，便于排错时对照 README-适配说明 */
        return __kbEmpty(String(err.code || 'KB_UNKNOWN'), String(err.message || '提取失败'));
    }

    var payload = res.payload;
    if (!payload || !payload.courses) {
        return __kbEmpty('KB_NO_PAYLOAD', '提取脚本未产出课程数据（emitParsedCourses 被关掉了？）');
    }

    var raw = res.raw || {};

    /* 语义网格 → 容器的 tables 计数契约。
       只保留行列与单元格数量，不再重复携带原文（原文在 payload 里已经结构化）。 */
    var tableSummary = {
        index: 0,
        id: raw.tableSelector || '',
        className: 'kb',
        caption: '',
        rowCount: raw.rowCount || 0,
        colCount: raw.colCount || 0,
        cellCount: raw.cells ? raw.cells.length : 0,
        rows: []
    };

    return {
        extractorVersion: res.extractorVersion || KB_ADAPTER_VERSION,
        capturedAt: (payload.meta && payload.meta.source) ? payload.meta.source.capturedAt : null,
        title: String((document && document.title) || ''),
        roleHint: __kbRoleHint(),
        tables: [tableSummary],
        gridCandidates: [],
        frameErrors: [],
        truncated: !!(raw.truncated),
        bytes: text.length,
        kb: {
            ok: true,
            schemaVersion: res.schemaVersion,
            adapterVersion: KB_ADAPTER_VERSION,
            elapsedMs: res.elapsedMs,
            waitMs: res.waitMs,
            tableSelector: raw.tableSelector || null
        },
        payload: payload
    };
}
