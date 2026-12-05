/* ============================================================================
 * render_probe.js —— 渲染就绪探针（ES5）
 *
 * 由 Kotlin 侧每 300ms 执行一次，返回：
 *   { ready, fingerprint, nodes, textLen, tables, gridNodes, hasScheduleNode }
 *
 * Kotlin 侧判定「页面真的渲染完了」的条件（对应方案流程第 7 步）：
 *   1. document.readyState === 'complete'
 *   2. 出现课表关键节点（table 或 timetable 类容器）
 *   3. 连续两次 fingerprint 完全一致（DOM 不再变化）
 *   4. 总耗时不超过 15 秒
 *
 * 探针本身极其轻量：只读长度与节点数，不遍历文本、不解析内容。
 * ========================================================================== */

function __cwProbe() {
    var doc = document;
    var body = doc.body;

    var nodes = body ? body.getElementsByTagName('*').length : 0;
    var textLen = body ? String(body.innerText || '').length : 0;
    var tables = doc.getElementsByTagName('table').length;

    var gridNodes = 0;
    try {
        gridNodes = doc.querySelectorAll(
            '[class*="timetable"],[class*="schedule"],[id*="timetable"],[id*="schedule"]'
        ).length;
    } catch (e) {
        gridNodes = 0;
    }

    // 指纹：节点数 + 文本长度 + 表格数 + 栅格容器数。
    // 页码、时间、在线人数这类每秒变化的文本会小幅影响 textLen，
    // 所以 Kotlin 侧允许连续两轮「完全相等」才算稳定，宁可多等 300ms。
    var fingerprint = nodes + '|' + textLen + '|' + tables + '|' + gridNodes;

    return {
        readyState: String(doc.readyState || ''),
        ready: doc.readyState === 'complete',
        fingerprint: fingerprint,
        nodes: nodes,
        textLen: textLen,
        tables: tables,
        gridNodes: gridNodes,
        hasScheduleNode: (tables > 0 || gridNodes > 0)
    };
}
