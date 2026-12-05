package com.local.courseweb

import android.net.Uri
import java.net.IDN

/**
 * 域名白名单（对应方案 S-07 / S-08 / D12）。
 *
 * 规则：
 * 1. 只放行 `https`；`http`、`file`、`content`、`intent`、`javascript`、自定义 scheme 一律不放行。
 * 2. 精确匹配，或匹配其子域（`allowSubdomains = true` 时）。
 *    判断方式是 `host.endsWith("." + rule)`，而不是 `contains(rule)` /
 *    `endsWith(rule)`，可以同时挡掉：
 *      - `jw.example.edu.cn.evil.com`（后缀伪装）
 *      - `evil-jw.example.edu.cn`（加前缀）
 *      - `evil.com/jw.example.edu.cn`（路径伪装，host 不同）
 * 3. 统一做 IDN → ASCII 归一化、转小写、去掉根域尾点，
 *    防止 `ｅｘａｍｐｌｅ.com`（全角）或 `example.com.`（尾点）这类绕过。
 * 4. 带 userinfo 的地址（`https://jw.example.edu.cn@evil.com`）由 `Uri.host` 天然解析成
 *    `evil.com`，同样会被挡掉。
 *
 * 这个类是无状态、不可变、线程安全的，可以在任意线程查询。
 */
class DomainWhitelist(
    hosts: Collection<String>,
    private val allowSubdomains: Boolean = true
) {

    private val rules: Set<String> = hosts.mapNotNull { normalizeHost(it) }.toSet()

    /** 归一化之后真正生效的规则数量，便于接入方自检配置写对没有 */
    val size: Int get() = rules.size

    /**
     * 判断一个完整 URL 是否允许加载 / 允许注入 JS。
     * 这是整个模块唯一的「放行入口」，所有拦截都收敛到这里。
     */
    fun isAllowed(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        // 只有 https 才有资格进入白名单判断
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        val host = normalizeHost(uri.host) ?: return false
        return isHostAllowed(host)
    }

    /** 只判断 host（用于 iframe、子资源等拿不到完整 URL 的场景） */
    fun isHostAllowed(host: String?): Boolean {
        val h = normalizeHost(host) ?: return false
        if (rules.contains(h)) return true
        if (!allowSubdomains) return false
        for (rule in rules) {
            // 注意：必须是 ".rule" 结尾，不能用 "rule" 结尾
            if (h.length > rule.length && h.endsWith(".$rule")) return true
        }
        return false
    }

    companion object {

        /**
         * 归一化域名；非法输入返回 null（调用方据此拒绝）。
         * 规则写得比较严，因为这里放过一个，后面所有安全设计都白做。
         */
        fun normalizeHost(raw: String?): String? {
            if (raw.isNullOrBlank()) return null

            var h = raw.trim().lowercase()
            // 去掉根域尾点：`example.com.` 与 `example.com` 在 DNS 上等价，但字符串比较不等价
            while (h.endsWith(".")) h = h.dropLast(1)
            if (h.isEmpty()) return null

            // IPv6 字面量（[::1]）与空 host 直接拒绝：教务系统不会用 IP 访问
            if (h.startsWith("[") || h.contains(':')) return null
            if (h.contains('/') || h.contains('@') || h.contains(' ') || h.contains('\\')) return null

            val ascii = try {
                IDN.toASCII(h, IDN.ALLOW_UNASSIGNED)
            } catch (t: Throwable) {
                return null
            }.lowercase()

            // 必须是「至少两级」的域名，避免把 "com" 这种写成规则直接放开整个顶级域
            if (!ascii.contains('.')) return null
            // 简单的字符集校验，禁止通配符与空白
            for (ch in ascii) {
                val ok = ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '-'
                if (!ok) return null
            }
            if (ascii.startsWith("-") || ascii.endsWith("-")) return null
            return ascii
        }

        /** 从 URL 里取 host（只用于展示与回调，不参与放行判断） */
        fun hostOf(url: String?): String? {
            if (url.isNullOrBlank()) return null
            return try {
                normalizeHost(Uri.parse(url).host)
            } catch (t: Throwable) {
                null
            }
        }

        /**
         * 内部地址：不触发「拦截弹窗」，也不允许注入脚本。
         * `about:blank` 是清会话时我们自己加载的占位页。
         */
        fun isInternalUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return true
            val lower = url.lowercase()
            return lower == "about:blank" ||
                lower.startsWith("about:") ||
                lower.startsWith("javascript:") ||
                lower.startsWith("data:")
        }

        /**
         * 去掉 query 与 fragment，只保留 `scheme://host/path`。
         * 有些教务把 `jsessionid` 拼在 URL 上，完整 URL 一旦落到日志或导出文件就是凭证泄露（S-25）。
         */
        fun stripQuery(url: String?): String? {
            if (url.isNullOrBlank()) return null
            return url.substringBefore('#').substringBefore('?')
        }
    }
}
