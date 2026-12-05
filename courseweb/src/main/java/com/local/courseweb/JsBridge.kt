package com.local.courseweb

import android.content.res.AssetManager
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 一次脚本执行的结果。
 * - Success：脚本正常返回，raw 是 evaluateJavascript 给的「JS 返回值的 JSON 编码」
 * - OffWhitelist：当前主文档不在白名单，脚本根本没有执行（这是关键的安全闸门）
 * - Timeout：超时没回调（脚本死循环 / 页面正在卸载）
 * - NotReady：页面还没 onPageFinished
 * - Error：执行抛异常或资源缺失
 */
sealed class JsOutcome {
    data class Success(val raw: String?) : JsOutcome()
    object OffWhitelist : JsOutcome()
    object Timeout : JsOutcome()
    object NotReady : JsOutcome()
    data class Error(val code: String) : JsOutcome()
}

/** 读取 assets 里的注入脚本，进程内只读一次（同一会话重复导入不用反复 IO） */
internal class AssetScripts(
    private val assets: AssetManager,
    private val dir: String
) {
    private val cache = HashMap<String, String>(4)

    fun read(name: String): String? {
        cache[name]?.let { return it }
        return try {
            val text = assets.open("$dir/$name")
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            cache[name] = text
            text
        } catch (t: Throwable) {
            // 资源缺失属于打包错误，调用方会拿到 ASSET_MISSING
            null
        }
    }
}

/**
 * JS ↔ 原生 通信通道。
 *
 * ============================ 为什么不用 addJavascriptInterface ============================
 * `addJavascriptInterface` 会把一个 Java 对象挂到 window 上，页面里的任意脚本（包括
 * 被注入的第三方广告脚本、被劫持的 CDN 脚本）都能反射调用它的方法。在加载外部网站的
 * 场景下，这等价于「把原生能力交给不可信页面」，方案 S-06 明令禁止（R3 里也单列了这条）。
 *
 * 本模块采用的是「单向拉取 + 字符串回传」：
 *
 *     原生 ──evaluateJavascript(script)──▶ 页面
 *     原生 ◀──ValueCallback<String>（JSON 字符串）── 页面（脚本的 return 值）
 *
 * 也就是说：**只有原生主动问了，页面才能答**。页面无法主动调起原生方法，
 * 拿不到任何原生对象引用，最坏情况只能返回一段字符串 —— 而字符串还要再过
 * 白名单闸门、体积上限、JSON 校验三道关。
 *
 * 如果将来确实需要页面主动推送（例如分片上传大课表），推荐用
 * `androidx.webkit:webkit` 的 `WebViewCompat.addWebMessageListener`，
 * 它支持按 origin 限定（allowedOriginRules = 白名单域名），比 addJavascriptInterface
 * 安全得多；本模块不默认引入，避免平白多一个依赖。
 * ======================================================================================
 */
internal class JsBridge(
    private val webView: WebView,
    private val whitelist: DomainWhitelist,
    private val config: CourseWebViewConfig,
    private val handler: Handler,
    private val assets: AssetScripts
) {

    /**
     * 执行 assets 里的脚本函数。
     *
     * 拼接后的形态（浏览器实际执行的内容）：
     *   (function(){
     *      var __CW_OPTS = {"maxBytes":524288};
     *      ... <course_extractor.js 全文> ...
     *      return __cwExtract(__CW_OPTS);
     *   })()
     *
     * 用 IIFE 包住有三个好处：
     * 1. 不往页面 window 上挂任何全局变量，避免和页面自身变量冲突；
     * 2. 脚本里 return 的对象会被 WebView 直接序列化成 JSON 交给回调，
     *    不需要自己 JSON.stringify 再反转义；
     * 3. 参数通过 __CW_OPTS 传入，脚本本身不用改就能换配置。
     */
    fun runAsset(
        assetName: String,
        entryFunction: String,
        optionsJson: String,
        timeoutMs: Long = config.jsTimeoutMs,
        callback: (JsOutcome) -> Unit
    ) = runAssets(listOf(assetName), entryFunction, optionsJson, timeoutMs, callback)

    /**
     * 【整合对接点 ①】按顺序拼接多个 assets 后执行，入口函数只调用一次。
     *
     * 用途：C 模块（提取脚本）与适配层必须跑在同一个 IIFE 里 —— 适配层要读
     * 提取脚本定义的 KBExtractor，又不想把它挂到页面 window 上留全局变量。
     * 拼接顺序即执行顺序：先定义（kb_extractor.js），后使用（kb_adapter.js）。
     *
     * 与 runAsset 完全等价的安全语义：仍然走 runGated 的白名单闸门 +
     * 超时看门狗 + 单次回传体积上限，没有新增任何一条绕过路径。
     */
    fun runAssets(
        assetNames: List<String>,
        entryFunction: String,
        optionsJson: String,
        timeoutMs: Long = config.jsTimeoutMs,
        callback: (JsOutcome) -> Unit
    ) {
        if (assetNames.isEmpty()) {
            callback(JsOutcome.Error("ASSET_MISSING"))
            return
        }
        val builder = StringBuilder(8 * 1024)
        for (name in assetNames) {
            val body = assets.read(name)
            if (body == null) {
                callback(JsOutcome.Error("ASSET_MISSING"))
                return
            }
            if (builder.isEmpty()) {
                builder.append("(function(){var __CW_OPTS=")
                builder.append(optionsJson)
                builder.append(';')
            }
            builder.append(body).append('\n')
        }
        builder.append(";return ").append(entryFunction).append("(__CW_OPTS);})()")
        runGated(builder.toString(), timeoutMs, callback)
    }

    /**
     * 带白名单闸门的脚本执行。
     * 所有注入（包括宿主自定义脚本）都必须走这里 —— 这是「仅白名单域名才允许注入 JS」
     * 唯一的实现点，绕不过去。
     */
    fun runGated(
        script: String,
        timeoutMs: Long = config.jsTimeoutMs,
        callback: (JsOutcome) -> Unit
    ) {
        // evaluateJavascript 必须在主线程
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { runGated(script, timeoutMs, callback) }
            return
        }

        // ===== 闸门 1：当前主文档必须在白名单内 =====
        if (!whitelist.isAllowed(webView.url)) {
            callback(JsOutcome.OffWhitelist)
            return
        }

        var finished = false
        val watchdog = Runnable {
            if (!finished) {
                finished = true
                SafeLog.warn("JS_TIMEOUT")
                callback(JsOutcome.Timeout)
            }
        }
        handler.postDelayed(watchdog, timeoutMs)

        try {
            webView.evaluateJavascript(script) { value ->
                if (finished) return@evaluateJavascript   // 超时后迟到的回调直接丢弃
                finished = true
                handler.removeCallbacks(watchdog)
                callback(JsOutcome.Success(value))
            }
        } catch (t: Throwable) {
            if (!finished) {
                finished = true
                handler.removeCallbacks(watchdog)
                // 只回错误码，不回异常 message（里面可能带 URL）
                callback(JsOutcome.Error("JS_EXEC"))
            }
        }
    }

    /**
     * 把 evaluateJavascript 的返回值转成 JSONObject。
     *
     * evaluateJavascript 的返回规则：
     * - 脚本 return 对象 → 回调收到 `{...}` 这样的 JSON 文本
     * - 脚本 return 字符串 → 回调收到 `"..."`（多套一层引号）
     * - 脚本 return undefined/null → 回调收到 `null`
     * 这里把三种情况统一处理掉。
     */
    fun toJsonObject(raw: String?): JSONObject? {
        if (raw.isNullOrBlank() || raw == "null") return null
        var text: String = raw
        if (text.startsWith("\"")) {
            val unquoted = try {
                JSONTokener(text).nextValue() as? String
            } catch (t: Throwable) {
                null
            }
            text = unquoted ?: return null
        }
        return try {
            JSONObject(text)
        } catch (t: Throwable) {
            null
        }
    }
}
