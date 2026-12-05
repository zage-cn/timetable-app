package com.local.courseweb

import android.content.SharedPreferences
import java.util.Calendar

/** 限频判定结果 */
internal sealed class RateCheck {
    object Allowed : RateCheck()
    class TooSoon(val remainingMs: Long) : RateCheck()
    class DailyLimit(val limit: Int) : RateCheck()
}

/**
 * 导入限频（对应 S-39：手动触发、同会话间隔 ≥ 60 秒、单日上限 10 次）。
 *
 * 这一条不是为了防用户，而是为了保护用户的账号：
 * 短时间反复刷新课表页，很容易触发学校 WAF 的风控规则，轻则封 IP，重则封号。
 *
 * 状态落在 SharedPreferences 里（只有「上次导入时间」「当天次数」两个数字，
 * 不含任何个人信息），这样杀进程重开也不会被绕过。
 */
internal class ImportRateLimiter(
    private val prefs: SharedPreferences,
    private val minIntervalMs: Long,
    private val maxPerDay: Int
) {

    fun check(now: Long = System.currentTimeMillis()): RateCheck {
        val today = dayKey(now)
        val savedDay = prefs.getString(KEY_DAY, null)
        val usedToday = if (savedDay == today) prefs.getInt(KEY_COUNT, 0) else 0

        if (maxPerDay > 0 && usedToday >= maxPerDay) {
            return RateCheck.DailyLimit(maxPerDay)
        }

        val lastAt = prefs.getLong(KEY_LAST_AT, 0L)
        if (lastAt > 0L) {
            val remaining = minIntervalMs - (now - lastAt)
            if (remaining > 0L) return RateCheck.TooSoon(remaining)
        }
        return RateCheck.Allowed
    }

    fun markUsed(now: Long = System.currentTimeMillis()) {
        val today = dayKey(now)
        val savedDay = prefs.getString(KEY_DAY, null)
        val used = if (savedDay == today) prefs.getInt(KEY_COUNT, 0) else 0
        prefs.edit()
            .putLong(KEY_LAST_AT, now)
            .putString(KEY_DAY, today)
            .putInt(KEY_COUNT, used + 1)
            .apply()
    }

    private fun dayKey(now: Long): String {
        val cal = Calendar.getInstance()
        cal.timeInMillis = now
        return "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.MONTH) + 1}-${cal.get(Calendar.DAY_OF_MONTH)}"
    }

    companion object {
        const val PREFS_NAME = "courseweb_rate_limit"
        private const val KEY_LAST_AT = "last_import_at"
        private const val KEY_DAY = "import_day"
        private const val KEY_COUNT = "import_count"
    }
}
