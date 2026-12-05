package com.local.courseweb

/**
 * 容器配置。所有安全相关的开关都显式写在这里，默认值一律取「更保守的一侧」
 * （对应方案第八章：安全项与体验项差距可忽略时取安全侧）。
 *
 * ============================================================================
 * ★★★ 换学校只需要改两个字段：entryUrl + allowedHosts ★★★
 * ============================================================================
 */
data class CourseWebViewConfig(

    /**
     * TODO ①：教务系统入口地址，必须是 https。
     * 例："https://jw.example.edu.cn/"
     * 产品方案 D1：不在代码里预置任何具体学校，此值由用户在配置页填写，
     * 这里只是模块的默认入口。
     */
    val entryUrl: String,

    /**
     * TODO ②：域名白名单。
     * 至少包含教务主域；如果学校 SSO 登录在别的域，必须把 SSO 域也加进来，
     * 否则登录跳转会被拦截。
     * 例：setOf("jw.example.edu.cn", "sso.example.edu.cn", "cas.example.edu.cn")
     *
     * 注意：写 "example.edu.cn" 会连同它的所有子域一起放行（allowSubdomains = true）。
     */
    val allowedHosts: Set<String>,

    /** 是否放行白名单域名的子域，默认 true（教务常见 jw / sso / cas 多级子域） */
    val allowSubdomains: Boolean = true,

    /**
     * 第三方 Cookie。SSO 跨子域登录偶尔需要，默认关闭。
     * 打开会削弱同源隔离，仅在用户明确遇到「登录后页面空白循环」时才建议开启（方案 R2）。
     */
    val enableThirdPartyCookies: Boolean = false,

    /** 等待渲染的最长时间，方案规定 15 秒 */
    val renderTimeoutMs: Long = 15_000L,

    /** 渲染探针轮询间隔 */
    val renderPollIntervalMs: Long = 300L,

    /** 连续多少轮 DOM 指纹一致才算「渲染完成」，方案要求 ≥ 2 */
    val stableRounds: Int = 2,

    /** 单次 evaluateJavascript 的超时，防止脚本卡死导致流程悬挂 */
    val jsTimeoutMs: Long = 10_000L,

    /** 单次回传数据上限（S-17：512KB） */
    val maxPayloadBytes: Int = 512 * 1024,

    /**
     * 证书固定（R-02）：首次访问记录证书公钥指纹，之后每次比对，变了就阻断。
     *
     * 教务入口域名由用户输入，静态 pin 不可行，所以用 TOFU。关闭后只剩系统信任链
     * 一层保护 —— 只有在校方证书频繁轮换、误报无法协调时才建议关闭。
     */
    val enableTofuPinning: Boolean = true,

    /** 两次导入的最小间隔（S-39：≥ 60 秒） */
    val minImportIntervalMs: Long = 60_000L,

    /** 单日导入次数上限（方案细则 2：10 次），<= 0 表示不限制 */
    val maxImportsPerDay: Int = 10,

    /** 是否输出调试日志。只在 debuggable 构建里真正生效，Release 恒为关闭（S-26） */
    val enableDebugLog: Boolean = false,

    /** 被拦截的站外链接是否允许「用系统浏览器打开」，默认关闭（D12） */
    val allowOpenInSystemBrowser: Boolean = false,

    /** 是否使用模块内置的拦截/错误弹窗。关闭后只回调，由宿主自己弹 */
    val showBuiltInDialogs: Boolean = true,

    /** 是否显示内置的「导入课表」悬浮按钮 */
    val showBuiltInImportButton: Boolean = true,

    /** 自定义 UA；null 表示跟随系统。仅在页面结构明显不匹配时使用（方案细则 3） */
    val userAgentOverride: String? = null,

    /** 渲染就绪是否必须出现课表关键节点（table / timetable 容器） */
    val requireScheduleNode: Boolean = true,

    /** 识别到教师端/管理端页面时拒绝提取（S-40） */
    val refuseNonStudentRole: Boolean = true,

    /**
     * 是否连白名单外的子资源（图片、字体、CDN 脚本）也拦掉。
     * 默认 false：很多教务会引用公共 CDN，全拦会让页面样式崩坏。
     * 打开后隐私更强，但可能影响页面显示，属于「按需收紧」的开关。
     */
    val blockThirdPartySubresources: Boolean = false,

    // ==========================================================================
    // 【整合对接点 ②】提取器装配（只决定「注入哪段脚本」，不参与任何安全判断）
    // 默认值即 B 模块自带的原始快照采集器；接 C 模块时改成
    //   extractorAssets = listOf("kb_extractor.js", "kb_adapter.js")
    //   extractorEntry  = "__cwExtract"（不用改）
    // ==========================================================================

    /** 注入的脚本资源名，按列表顺序拼接执行（都在 assets/courseweb/ 下） */
    val extractorAssets: List<String> = listOf("course_extractor.js"),

    /** 脚本入口函数名，与最后一个资源里定义的函数同名 */
    val extractorEntry: String = "__cwExtract",

    /**
     * 透传给提取脚本的附加参数，会合并进 `__CW_OPTS`。
     * 目前只有 totalWeeks（周次裁剪范围）这类「配置」用途，
     * 不要放任何会改变安全判断的东西。
     */
    val extractorOptions: Map<String, Any> = emptyMap()
) {

    /**
     * 配置自检。返回 null 表示通过，否则返回给开发者看的错误说明。
     * 这些错误在 setup() 时直接抛异常，避免「配错了还以为在跑」。
     */
    fun validate(): String? {
        if (entryUrl.isBlank()) return "entryUrl 不能为空"
        if (!entryUrl.startsWith("https://", ignoreCase = true)) {
            return "entryUrl 必须是 https:// 开头（S-01 全局禁止明文 HTTP）"
        }
        if (allowedHosts.isEmpty()) return "allowedHosts 不能为空，至少配置一个教务域名"
        allowedHosts.forEach { host ->
            if (DomainWhitelist.normalizeHost(host) == null) return "非法域名：$host"
        }
        if (DomainWhitelist.hostOf(entryUrl) == null) return "entryUrl 解析不出合法域名：$entryUrl"
        if (renderTimeoutMs < 3_000L) return "renderTimeoutMs 过小，至少 3000ms"
        if (renderPollIntervalMs < 100L) return "renderPollIntervalMs 过小，至少 100ms"
        if (stableRounds < 2) return "stableRounds 至少为 2（要求连续两轮 DOM 快照一致）"
        if (maxPayloadBytes !in 64 * 1024..4 * 1024 * 1024) return "maxPayloadBytes 需在 64KB–4MB 之间"
        if (minImportIntervalMs < 1_000L) return "minImportIntervalMs 过小，会变成高频访问学校系统"
        if (extractorAssets.isEmpty()) return "extractorAssets 不能为空，至少一个注入脚本"
        if (!ENTRY_NAME.matches(extractorEntry)) return "extractorEntry 不是合法的函数名：$extractorEntry"
        return null
    }

    private companion object {
        /**
         * 入口函数名只允许 JS 标识符（不含 `$`，本模块的入口叫 __cwExtract），
         * 避免有人把 `foo();evil()` 这种串拼进注入脚本。
         */
        val ENTRY_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
    }
}
