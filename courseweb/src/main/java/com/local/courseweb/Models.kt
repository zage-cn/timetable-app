package com.local.courseweb

/**
 * 统一异常模型。
 *
 * 设计原则：
 * 1. 只携带「错误码 + 最小必要上下文」，绝不携带 Cookie、Authorization、
 *    完整 URL、页面 HTML 片段（S-25）。
 * 2. 每个异常自带面向用户的文案，文案与产品方案 4.3 一致，
 *    避免各个页面各写一套说法。
 * 3. 面向用户的文案里只出现「域名」，不出现完整路径与查询串。
 */
sealed class Failure(val code: String) {

    /** 给用户看的一句话。UI 直接展示即可。 */
    abstract fun userMessage(): String

    /** 跳转 / 加载的目标不在白名单内 */
    class NotWhitelisted(val host: String?) : Failure("E_NOT_WHITELIST") {
        override fun userMessage(): String =
            "该链接指向 ${host ?: "站外域名"}，不在应用允许的教务域名内，已拦截。"
    }

    /** TLS 证书异常。所有路径都必须 cancel，绝不会 proceed（S-02） */
    class SslError(val primaryCode: Int, val host: String?) : Failure("E_SSL") {
        override fun userMessage(): String =
            "该网站的安全证书有问题（错误码 $primaryCode），为保护你的账号，已中止访问。"
    }

    /**
     * 证书指纹与首次记录的不一致（R-02）。两种可能：学校换证，或有人在中间解密。
     * 在用户明确确认之前一律阻断导入，并且本次会话的 Cookie 会被清掉。
     */
    class CertPinMismatch(val host: String?, val issuer: String?) : Failure("E_CERT_PIN") {
        override fun userMessage(): String {
            val who = host ?: "该网站"
            val by = if (issuer.isNullOrBlank()) "未知" else issuer
            return "$who 的证书和上次记录的不一致（本次颁发者：$by）。" +
                "可能是学校更换了证书，也可能是有人在中间解密你的流量。" +
                "为安全起见已停止导入并清除本次会话；确认是学校换证后可点「更新指纹」继续。"
        }
    }

    /** 主文档加载失败：断网、DNS 失败、连接被拒绝等 */
    class LoadError(
        val errorCode: Int,
        val description: String?,
        val host: String?
    ) : Failure("E_LOAD") {
        override fun userMessage(): String =
            "页面加载失败（错误码 $errorCode）。已保存的课表仍可查看，也可以稍后重试。"
    }

    /** HTTP 4xx / 5xx */
    class HttpError(val statusCode: Int, val host: String?) : Failure("E_HTTP") {
        override fun userMessage(): String =
            "教务系统返回 HTTP $statusCode，请稍后重试。"
    }

    /** 15 秒内页面仍未稳定 */
    object RenderTimeout : Failure("E_RENDER_TIMEOUT") {
        override fun userMessage(): String =
            "页面可能仍在加载。请等课表显示完整后再点一次「导入课表」。"
    }

    /** 页面尚未 onPageFinished 就点了导入 */
    object PageNotReady : Failure("E_NOT_READY") {
        override fun userMessage(): String =
            "页面还没加载完成，请等加载结束后再导入。"
    }

    /**
     * 触发限频（S-39）。
     * @param retryAfterMs 距离下次可导入还剩多少毫秒；dailyLimit 为 true 时该值无意义
     */
    class RateLimited(val retryAfterMs: Long, val dailyLimit: Boolean) : Failure("E_RATE_LIMIT") {
        override fun userMessage(): String =
            if (dailyLimit) {
                "今天的导入次数已达上限（防止频繁访问学校系统），请明天再试。"
            } else {
                val seconds = ((retryAfterMs + 999L) / 1000L).coerceAtLeast(1L)
                "刚刚已导入过，请 $seconds 秒后再试，避免频繁访问学校系统。"
            }
    }

    /** 当前页面不在白名单，禁止执行任何脚本 */
    object JsBlocked : Failure("E_JS_BLOCKED") {
        override fun userMessage(): String =
            "当前页面不在白名单内，已禁止执行脚本。"
    }

    /** 脚本执行超时 */
    object JsTimeout : Failure("E_JS_TIMEOUT") {
        override fun userMessage(): String =
            "页面脚本执行超时，请重试一次。"
    }

    /** 回传数据超过上限，已丢弃 */
    class PayloadTooLarge(val bytes: Int) : Failure("E_PAYLOAD") {
        override fun userMessage(): String =
            "页面数据过大（约 ${bytes / 1024} KB），已停止导入。"
    }

    /** 识别到教师端 / 管理端页面（S-40） */
    object NonStudentRole : Failure("E_ROLE") {
        override fun userMessage(): String =
            "当前页面看起来是教师端或管理端。请用学生账号打开自己的课表后再导入。"
    }

    /** WebView 渲染进程被系统回收或崩溃 */
    class RenderProcessGone(val didCrash: Boolean) : Failure("E_RENDER_GONE") {
        override fun userMessage(): String =
            "页面渲染进程异常退出，已为你重新打开教务页面。"
    }

    /** 兜底内部错误，detail 只放短错误码，不放异常信息（异常信息可能夹带 URL） */
    class InternalError(val detail: String) : Failure("E_INTERNAL") {
        override fun userMessage(): String =
            "处理失败（$detail），请重试，或改为手动录入课程。"
    }
}

/**
 * 一次采集的来源元数据，直接对应方案 6.2 `meta.source` 的一部分。
 * 上层用它记录「从哪个页面、什么时候、用哪个版本脚本采到的」。
 *
 * 注意 `finalUrlWithoutQuery` 已经去掉 query 与 fragment：
 * 有些教务把 jsessionid 拼在 URL 上，完整 URL 落到数据库或导出文件就是凭证泄露。
 */
data class CaptureMeta(
    val host: String?,
    val pageTitle: String?,
    val finalUrlWithoutQuery: String?,
    val capturedAtMillis: Long,
    val extractorVersion: String?,
    val tableCount: Int,
    val gridCount: Int,
    val truncated: Boolean,
    val roleHint: String?
)

/**
 * 清会话结果。方案 S-22 要求「删除是同步且可验证的」，
 * 所以这里返回的是「逐项是否确认清干净」，而不是一句「已清除」。
 */
data class CleanReport(
    val cookiesVerifiedEmpty: Boolean,
    val webStorageCleared: Boolean,
    val cacheCleared: Boolean,
    val historyCleared: Boolean,
    val formDataCleared: Boolean
) {
    val allOk: Boolean
        get() = cookiesVerifiedEmpty && webStorageCleared && cacheCleared &&
            historyCleared && formDataCleared

    companion object {
        fun none() = CleanReport(false, false, false, false, false)
    }
}
