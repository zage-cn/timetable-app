package com.local.courseweb

import android.util.Log

/**
 * 脱敏日志（对应方案 S-25 / S-26 / S-27）。
 *
 * 这个类存在的意义不是「方便打印」，而是「让打印变得很难出错」：
 *
 * 1. 默认关闭。只有「debuggable 构建 + 配置里显式打开 enableDebugLog」才输出。
 *    Release 包里 setEnabled 永远是 false，连字符串拼接都不会发生。
 * 2. 只接受「键 + 值」形式的白名单字段（时间、步骤、错误码、耗时、条目数）。
 * 3. 值只允许 Number / Boolean / 短枚举名。字符串一律走敏感词过滤，
 *    命中 cookie / token / session / 密码 / "://" / "?" / "@" 就整段替换成
 *    `[redacted:长度]`，连长度之外的信息都不留。
 * 4. 不提供「打印整段 HTML / 打印 URL」的入口：这两个是最典型的泄露源。
 *
 * 使用示例：
 *   SafeLog.step("IMPORT_OK", "tables" to 3, "bytes" to 4096)
 *   SafeLog.warn("SSL_BLOCKED", "code" to -2)
 */
object SafeLog {

    private const val TAG = "CourseWeb"

    @Volatile
    var enabled: Boolean = false
        private set

    /**
     * @param debuggable 构建是否可调试（由 applicationInfo.flags 判断，不依赖 BuildConfig）
     * @param userEnabled 配置里的开关
     */
    fun setEnabled(debuggable: Boolean, userEnabled: Boolean) {
        enabled = debuggable && userEnabled
    }

    fun step(code: String, vararg fields: Pair<String, Any?>) = log('D', code, fields)

    fun warn(code: String, vararg fields: Pair<String, Any?>) = log('W', code, fields)

    private fun log(level: Char, code: String, fields: Array<out Pair<String, Any?>>) {
        if (!enabled) return
        val sb = StringBuilder(64)
        sb.append(code)
        for ((key, value) in fields) {
            sb.append(' ').append(key).append('=').append(sanitize(value))
        }
        val line = sb.toString()
        try {
            if (level == 'W') Log.w(TAG, line) else Log.d(TAG, line)
        } catch (t: Throwable) {
            // 日志本身不允许影响主流程（例如单元测试环境没有 Log）
        }
    }

    /** 值清洗：能确定的才放行，不确定的一律打码 */
    private fun sanitize(value: Any?): String = when (value) {
        null -> "null"
        is Int, is Long, is Short, is Byte -> value.toString()
        is Float, is Double -> String.format(java.util.Locale.US, "%.2f", value)
        is Boolean -> value.toString()
        is String -> if (isSafeToken(value)) value else "[redacted:${value.length}]"
        else -> value.javaClass.simpleName
    }

    /**
     * 只放行「短、纯字母数字下划线、且不含敏感词」的字符串。
     * 这样即使某天有人误传了 Cookie 或 URL，也会被打码而不是进 Logcat。
     */
    private fun isSafeToken(s: String): Boolean {
        if (s.isEmpty() || s.length > 32) return false
        val lower = s.lowercase()
        val banned = arrayOf(
            "cookie", "token", "session", "auth", "password", "passwd", "pwd",
            "jsessionid", "student", "学号", "://", "?", "@", "=", "&", "\n"
        )
        for (b in banned) {
            if (lower.contains(b)) return false
        }
        for (ch in s) {
            if (!(ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-' || ch == '.')) {
                return false
            }
        }
        return true
    }
}
