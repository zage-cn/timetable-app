package io.github.zagecn.timetable.webimport

import android.content.Context
import com.local.courseweb.DomainWhitelist

/**
 * 教务入口配置（用户自填，对应决策 D1「不预置任何学校」）。
 *
 * 只存三类东西：入口 URL、派生的域名白名单、学校显示名。
 * **不存账号、不存密码、不存 Cookie、不存学号** —— 登录只在 WebView 页面里由用户自己完成（S-09/S-11）。
 *
 * 用普通 SharedPreferences 而不是加密存储，是因为这里只有「学校地址」这一公开信息；
 * 课表与偏好仍走 D 模块的 Keystore 加密存储。
 */
data class SchoolProfile(
    val entryUrl: String,
    val allowedHosts: Set<String>,
    val schoolName: String? = null,
    val schoolId: String? = null
)

class SchoolEntryStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun read(): SchoolProfile? {
        val url = prefs.getString(KEY_ENTRY_URL, null)?.trim().orEmpty()
        if (url.isEmpty()) return null
        val hosts = prefs.getString(KEY_HOSTS, null)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        val effective = hosts.ifEmpty { deriveHosts(url) }.toSet()
        if (effective.isEmpty()) return null
        return SchoolProfile(
            entryUrl = url,
            allowedHosts = effective,
            schoolName = prefs.getString(KEY_SCHOOL_NAME, null),
            schoolId = prefs.getString(KEY_SCHOOL_ID, null)
        )
    }

    fun save(profile: SchoolProfile) {
        prefs.edit()
            .putString(KEY_ENTRY_URL, profile.entryUrl)
            .putString(KEY_HOSTS, profile.allowedHosts.joinToString(","))
            .putString(KEY_SCHOOL_NAME, profile.schoolName)
            .putString(KEY_SCHOOL_ID, profile.schoolId)
            .apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    /**
     * R-04：是否只允许教育域名（默认开启）。
     * 开启时，非教育后缀的入口在录入阶段就被挡下；关闭需要用户主动去菜单里改，
     * 改完还要再过一次带警告的确认框。
     */
    fun isEduOnly(): Boolean = prefs.getBoolean(KEY_EDU_ONLY, true)

    fun setEduOnly(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_EDU_ONLY, enabled).apply()
    }

    companion object {
        private const val PREFS_NAME = "school_entry"
        private const val KEY_ENTRY_URL = "entry_url"
        private const val KEY_HOSTS = "allowed_hosts"
        private const val KEY_SCHOOL_NAME = "school_name"
        private const val KEY_SCHOOL_ID = "school_id"
        private const val KEY_EDU_ONLY = "edu_only"

        /**
         * 从入口 URL 派生白名单域名。
         *
         * 做法：取「学校主域」（edu.cn / gov.cn 这类二级后缀取三段，其余取两段），
         * 这样 jw.xxx.edu.cn 与 sso.xxx.edu.cn、cas.xxx.edu.cn 都能放行，
         * 不必让用户在登录被拦时反复改配置。
         *
         * 注意：主域 + allowSubdomains 是 B 模块文档里明确推荐的配置方式，
         * 它不会放行 xxx.edu.cn.evil.com 这类伪装域名（判断用 ".domain" 后缀匹配）。
         */
        fun deriveHosts(entryUrl: String): Set<String> {
            // 走容器的归一化（IDN / 大小写 / 尾点），和放行判断用同一套规则，避免"存进去的"和"比对的"不一致
            val host = DomainWhitelist.hostOf(entryUrl) ?: return emptySet()
            if (host.isEmpty()) return emptySet()

            val labels = host.split('.').filter { it.isNotEmpty() }
            if (labels.size < 2) return emptySet()

            val suffix2 = labels.takeLast(2).joinToString(".")
            val take = if (suffix2 in TWO_LEVEL_SUFFIXES && labels.size >= 3) 3 else 2
            val base = labels.takeLast(take).joinToString(".")
            return setOf(base)
        }

        /** 常见的二级公共后缀：这些情况下学校主域是「三段」 */
        private val TWO_LEVEL_SUFFIXES = setOf(
            "edu.cn", "gov.cn", "com.cn", "net.cn", "org.cn",
            "edu.hk", "edu.tw", "edu.mo", "ac.cn", "ac.uk", "edu.au", "edu.sg"
        )

        /**
         * 教育类后缀集合（审计 R-04）。
         * 判断用「等于」或「.后缀 结尾」，不做 contains —— 防止 evil-edu.cn.com 这类伪装。
         */
        private val EDUCATION_SUFFIXES = setOf(
            "edu.cn", "edu.hk", "edu.tw", "edu.mo", "edu.sg", "edu.my", "edu.au",
            "edu.jp", "edu.kr", "edu.in", "edu.pk", "edu.vn", "edu.ph", "edu.tr",
            "ac.cn", "ac.uk", "ac.jp", "ac.kr", "ac.nz", "ac.in",
            "sch.uk", "k12.cn", "edu" // "edu" 是国际通用教育顶级域，如 mit.edu
        )

        /**
         * 这个域名是不是教育机构域名。
         * 只做"看起来像学校"的粗筛，真正的信任仍是「用户确认 + 证书指纹」，
         * 但它能挡住最常见的钓鱼形态：把学校名字塞进一个非教育域名里。
         */
        fun isEducationHost(host: String?): Boolean {
            val h = DomainWhitelist.normalizeHost(host) ?: return false
            return EDUCATION_SUFFIXES.any { suffix ->
                h == suffix || h.endsWith(".$suffix")
            }
        }
    }
}
