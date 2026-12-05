package com.local.courseweb

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * ============================================================================
 * CourseWebView —— 教务页面安全容器
 * ============================================================================
 *
 * 一个可以直接放进布局 / 代码 new 出来的 FrameLayout：
 *
 *   ┌──────────────────────────────────────────┐
 *   │ [进度条 3dp]                              │
 *   │ [拦截/错误提示条，默认隐藏]                 │
 *   │                                          │
 *   │              WebView（教务页面）           │
 *   │                                          │
 *   │                          [导入课表] 按钮   │
 *   └──────────────────────────────────────────┘
 *
 * 对外只有 7 个方法：
 *   setup()                 配置 + 初始化
 *   loadEntry()             打开教务入口
 *   importCurrentSchedule() 手动触发导入（等渲染 → 注入脚本 → 回传 JSON）
 *   injectScript()          动态注入自定义脚本（同样受白名单约束）
 *   clearSession()          一键清 Cookie / WebStorage / 缓存 / 历史
 *   handleBackPress()       接管返回键
 *   destroy()               释放 WebView
 *
 * 线程约定：所有 public 方法都可以在任意线程调用，内部统一切到主线程；
 * 所有回调都在主线程触发。
 *
 * 数据流向（重要）：
 *   教务页面 DOM ──JS 只读采集──▶ 容器 ──onImported(json)──▶ 上层解析/入库
 *   模块内部**没有任何网络出口**，也不落盘，JSON 只向上抛一次，之后就不管了。
 */
class CourseWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    /**
     * 容器事件回调。全部有默认空实现，接哪几个就覆写哪几个。
     */
    interface Callbacks {
        /** 加载进度 0–100 */
        fun onProgress(progress: Int) {}

        /** 主文档开始加载（只给 host，不给完整 URL） */
        fun onPageStarted(host: String?) {}

        /** 主文档加载完成（此时课表可能还没渲染，别急着导入） */
        fun onPageFinished(host: String?) {}

        /** 渲染就绪：DOM 连续两轮没变化，可以注入了 */
        fun onRenderReady(elapsedMs: Long) {}

        /**
         * 拿到课程 JSON —— 这就是唯一的数据出口。
         * 模块保证：这个字符串只会出现在这里，不会被发送到任何服务器。
         */
        fun onImported(json: String, meta: CaptureMeta) {}

        /** 页面里没有可识别的课表结构 */
        fun onImportEmpty() {}

        /** 任何失败都会走这里，文案直接用 failure.userMessage() */
        fun onFailure(failure: Failure) {}

        /** 拦截了一次白名单外的跳转 */
        fun onBlockedNavigation(host: String?, mainFrame: Boolean) {}

        /** 清会话完成，报告逐项结果 */
        fun onSessionCleared(report: CleanReport) {}
    }

    // ------------------------------------------------------------------
    // 基础状态
    // ------------------------------------------------------------------
    private val mainHandler = Handler(Looper.getMainLooper())

    private var config: CourseWebViewConfig? = null
    private var callbacks: Callbacks = object : Callbacks {}
    private var whitelist: DomainWhitelist? = null
    private var rateLimiter: ImportRateLimiter? = null

    private var webView: WebView? = null
    private var jsBridge: JsBridge? = null
    private var renderWaiter: RenderWaiter? = null

    // ---- R-02 证书 TOFU：探测在单线程池里跑，绝不占用主线程 ----
    private var pinVerifier: TofuPinVerifier? = null
    private var pinExecutor: ExecutorService? = null

    /** 本次会话最近一次校验通过的 host，避免每个子页面都重复探测同一域名 */
    private var lastVerifiedHost: String? = null

    /** 指纹不一致的 host：非空时禁止导入，直到用户确认"确实是学校换证" */
    private var pinMismatchHost: String? = null
    private var pendingCertInfo: HostCertInfo? = null

    /** 每次主文档开始加载 +1，用于丢弃「上一页迟到的脚本结果」 */
    private var pageGeneration = 0
    private var pageFinished = false
    private var importInFlight = false

    private var lastDialogMessage: String? = null
    private var lastDialogAtMs = 0L

    val isPageReady: Boolean get() = pageFinished

    // ------------------------------------------------------------------
    // 内置 UI
    // ------------------------------------------------------------------
    private val progressBar = ProgressBar(
        context, null, android.R.attr.progressBarStyleHorizontal
    ).apply {
        max = 100
        progress = 0
        progressTintList = ColorStateList.valueOf(COLOR_PRIMARY)
        visibility = View.GONE
    }

    private val banner = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 13f
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = GradientDrawable().apply { setColor(COLOR_BANNER) }
        visibility = View.GONE
        setOnClickListener { visibility = View.GONE }
    }

    private val importButton = Button(context).apply {
        text = "导入课表"
        isAllCaps = false
        setTextColor(Color.WHITE)
        textSize = 15f
        background = GradientDrawable().apply {
            cornerRadius = dp(26).toFloat()
            setColor(COLOR_PRIMARY)
        }
        setPadding(dp(22), dp(10), dp(22), dp(10))
        visibility = View.GONE
        setOnClickListener { importCurrentSchedule() }
    }

    private val hideBannerTask = Runnable { banner.visibility = View.GONE }

    init {
        setBackgroundColor(Color.WHITE)

        addView(
            progressBar,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(3), Gravity.TOP)
        )

        val bannerLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        )
        bannerLp.topMargin = dp(3)
        addView(banner, bannerLp)

        val buttonLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END
        )
        buttonLp.setMargins(dp(16), dp(16), dp(16), dp(24))
        addView(importButton, buttonLp)
    }

    // ==================================================================
    // 初始化
    // ==================================================================

    /**
     * 必须在 loadEntry() 之前调用一次。
     * 配置不合法会直接抛 IllegalArgumentException（配置错误属于开发期问题，
     * 让它早点炸，比线上表现为「页面白屏 / 抓不到数据」好排查得多）。
     */
    fun setup(config: CourseWebViewConfig, callbacks: Callbacks = object : Callbacks {}) {
        val error = config.validate()
        require(error == null) { error ?: "" }

        runOnMain {
            releaseWebView()

            this.config = config
            this.callbacks = callbacks
            this.whitelist = DomainWhitelist(config.allowedHosts, config.allowSubdomains)
            this.rateLimiter = ImportRateLimiter(
                context.applicationContext.getSharedPreferences(
                    ImportRateLimiter.PREFS_NAME, Context.MODE_PRIVATE
                ),
                config.minImportIntervalMs,
                config.maxImportsPerDay
            )

            SafeLog.setEnabled(isDebuggable(), config.enableDebugLog)
            importButton.visibility = if (config.showBuiltInImportButton) View.VISIBLE else View.GONE

            // R-02：装配证书指纹校验（TOFU）
            this.pinVerifier = TofuPinVerifier(context.applicationContext, config.enableTofuPinning)
            this.pinExecutor?.shutdownNow()
            this.pinExecutor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "cw-cert-pin").apply { isDaemon = true }
            }
            this.lastVerifiedHost = null
            this.pinMismatchHost = null
            this.pendingCertInfo = null

            installWebView()
            SafeLog.step("SETUP_OK", "hosts" to (whitelist?.size ?: 0))
        }
    }

    /**
     * 创建 WebView 并挂上安全配置与各 Client。
     * 单独抽出来是为了「渲染进程崩溃后原地重建」。
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun installWebView() {
        val cfg = config ?: return
        val wl = whitelist ?: return

        val wv = WebView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.WHITE)
        }
        SecureWebViewFactory.apply(wv, cfg)

        val assets = AssetScripts(context.assets, ASSET_DIR)
        val bridge = JsBridge(wv, wl, cfg, mainHandler, assets)
        val waiter = RenderWaiter(bridge, cfg, mainHandler)

        wv.webViewClient = CourseWebViewClient(wl, cfg, clientListener)
        wv.webChromeClient = CourseChromeClient { progress -> updateProgress(progress) }

        jsBridge = bridge
        renderWaiter = waiter
        webView = wv

        // index 0：让 WebView 位于进度条 / 提示条 / 按钮之下
        addView(wv, 0)
    }

    // ==================================================================
    // 加载
    // ==================================================================

    /** 打开配置里的教务入口 */
    fun loadEntry() {
        runOnMain {
            val cfg = config ?: return@runOnMain
            val wv = webView ?: return@runOnMain
            val wl = whitelist ?: return@runOnMain

            if (!wl.isAllowed(cfg.entryUrl)) {
                dispatchFailure(Failure.NotWhitelisted(DomainWhitelist.hostOf(cfg.entryUrl)))
                return@runOnMain
            }

            // R-02：先核对证书指纹再加载。指纹不一致时不把登录页交给中间人，
            // 这一步是「阻断」而不是「提示后继续」——确认入口在下面的弹窗里。
            verifyPinThen(cfg.entryUrl, DomainWhitelist.hostOf(cfg.entryUrl)) { proceed ->
                if (!proceed) return@verifyPinThen
                pageFinished = false
                SafeLog.step("LOAD_ENTRY", "host" to (DomainWhitelist.hostOf(cfg.entryUrl) ?: "unknown"))
                wv.loadUrl(cfg.entryUrl)
            }
        }
    }

    /** 重新加载当前页（登录态判定失败、页面白屏时用） */
    fun reload() {
        runOnMain {
            pageFinished = false
            webView?.reload()
        }
    }

    /** 返回键交给容器处理；返回 true 表示已消费 */
    fun handleBackPress(): Boolean {
        val wv = webView ?: return false
        return if (wv.canGoBack()) {
            wv.goBack()
            true
        } else {
            false
        }
    }

    fun currentHost(): String? = webView?.let { DomainWhitelist.hostOf(it.url) }

    // ==================================================================
    // 导入课表：等待渲染 → 注入脚本 → 把 JSON 抛给上层
    // ==================================================================

    /**
     * 手动触发一次导入。
     *
     * 完整链路：
     *   1. 白名单校验（当前页）
     *   2. 页面加载完成校验
     *   3. 限频校验（60 秒 / 单日 10 次）
     *   4. 等 DOM 稳定（最长 15 秒）
     *   5. 注入 course_extractor.js
     *   6. 校验返回体积 / JSON / 角色
     *   7. callbacks.onImported(json, meta) —— 到此为止，模块不再碰这份数据
     */
    fun importCurrentSchedule() = runOnMain { startImport() }

    private fun startImport() {
        val cfg = config ?: return
        val wv = webView ?: return
        val wl = whitelist ?: return
        val limiter = rateLimiter ?: return
        val waiter = renderWaiter ?: return

        if (importInFlight) {
            SafeLog.step("IMPORT_BUSY")
            return
        }

        // ---- 1. 白名单 ----
        val currentUrl = wv.url
        if (!wl.isAllowed(currentUrl)) {
            dispatchFailure(Failure.NotWhitelisted(DomainWhitelist.hostOf(currentUrl)))
            showBanner("当前页面不在白名单内，已禁止导入")
            return
        }

        // ---- 1.5 证书指纹（R-02）：只要这次会话出现过不一致，一律不许导 ----
        val blockedHost = pinMismatchHost
        if (blockedHost != null) {
            dispatchFailure(Failure.CertPinMismatch(blockedHost, pendingCertInfo?.issuerName()))
            return
        }

        // ---- 2. 页面是否加载完 ----
        if (!pageFinished) {
            dispatchFailure(Failure.PageNotReady)
            return
        }

        // ---- 3. 限频 ----
        when (val r = limiter.check()) {
            is RateCheck.TooSoon -> {
                dispatchFailure(Failure.RateLimited(r.remainingMs, dailyLimit = false))
                return
            }
            is RateCheck.DailyLimit -> {
                dispatchFailure(Failure.RateLimited(0L, dailyLimit = true))
                return
            }
            RateCheck.Allowed -> Unit
        }
        limiter.markUsed()

        // ---- 4. 等渲染 ----
        importInFlight = true
        val generation = pageGeneration
        SafeLog.step("IMPORT_START")

        waiter.awaitStable { ready, elapsed ->
            if (generation != pageGeneration) {
                // 等渲染的过程中用户跳走了，丢弃本次
                importInFlight = false
                SafeLog.step("IMPORT_STALE")
                return@awaitStable
            }
            if (!ready) {
                importInFlight = false
                dispatchFailure(Failure.RenderTimeout)
                return@awaitStable
            }
            callbacks.onRenderReady(elapsed)
            // ---- 5. 注入 ----
            runExtractor(generation)
        }
    }

    /** 注入提取脚本并处理返回值 */
    private fun runExtractor(generation: Int) {
        val cfg = config ?: return
        val bridge = jsBridge ?: return

        // 注入参数：体量上限（S-17）+ 宿主透传的附加配置（如 totalWeeks）
        val options = JSONObject().put("maxBytes", cfg.maxPayloadBytes)
        cfg.extractorOptions.forEach { (key, value) ->
            // 只接受能进 JSON 的基础类型；写错了是开发期问题，直接跳过不影响主流程
            runCatching { options.put(key, value) }
        }

        // 【整合对接点 ③】资源列表 + 入口函数都来自配置（默认值仍指向 B 自带采集器）。
        // 白名单闸门、超时、体积校验、角色校验全部在下面这段之外，一行未改。
        bridge.runAssets(
            assetNames = cfg.extractorAssets,
            entryFunction = cfg.extractorEntry,
            optionsJson = options.toString(),
            timeoutMs = cfg.jsTimeoutMs
        ) { outcome ->
            importInFlight = false

            if (generation != pageGeneration) {
                SafeLog.step("EXTRACT_STALE")
                return@runAssets
            }

            when (outcome) {
                is JsOutcome.Success -> handleExtractSuccess(outcome.raw)
                JsOutcome.OffWhitelist -> dispatchFailure(Failure.JsBlocked)
                JsOutcome.NotReady -> dispatchFailure(Failure.PageNotReady)
                JsOutcome.Timeout -> dispatchFailure(Failure.JsTimeout)
                is JsOutcome.Error -> dispatchFailure(Failure.InternalError(outcome.code))
            }
        }
    }

    private fun handleExtractSuccess(raw: String?) {
        val cfg = config ?: return
        val bridge = jsBridge ?: return

        if (raw.isNullOrBlank() || raw == "null") {
            callbacks.onImportEmpty()
            return
        }

        // ---- 6a. 硬体积上限（double check，JS 侧已按 maxBytes 截断） ----
        val bytes = raw.toByteArray(Charsets.UTF_8).size
        val hardLimit = cfg.maxPayloadBytes * 2
        if (bytes > hardLimit) {
            dispatchFailure(Failure.PayloadTooLarge(bytes))
            return
        }

        // ---- 6b. JSON 合法性 ----
        val obj = bridge.toJsonObject(raw)
        if (obj == null) {
            dispatchFailure(Failure.InternalError("JSON_PARSE"))
            return
        }

        // ---- 6c. 角色校验（S-40：教师端不抓） ----
        val roleHint = obj.optString("roleHint", "unknown")
        if (cfg.refuseNonStudentRole && roleHint == "teacher") {
            dispatchFailure(Failure.NonStudentRole)
            return
        }

        val tableCount = obj.optJSONArray("tables")?.length() ?: 0
        val gridCount = obj.optJSONArray("gridCandidates")?.length() ?: 0
        if (tableCount == 0 && gridCount == 0) {
            // 页面里没有任何表格/格栅结构 → 判定「当前页面不是课表页」
            callbacks.onImportEmpty()
            return
        }

        val meta = CaptureMeta(
            host = currentHost(),
            pageTitle = obj.optString("title").takeIf { it.isNotBlank() },
            finalUrlWithoutQuery = DomainWhitelist.stripQuery(webView?.url),
            capturedAtMillis = System.currentTimeMillis(),
            extractorVersion = obj.optString("extractorVersion").takeIf { it.isNotBlank() },
            tableCount = tableCount,
            gridCount = gridCount,
            truncated = obj.optBoolean("truncated", false),
            roleHint = roleHint
        )

        SafeLog.step("IMPORT_OK", "tables" to tableCount, "grids" to gridCount, "bytes" to bytes)

        // ---- 7. 唯一出口 ----
        // 这里之后，模块不再持有、不落盘、不发送这份数据。落库与解析全部在上层。
        callbacks.onImported(obj.toString(), meta)
    }

    // ==================================================================
    // 自定义脚本注入
    // ==================================================================

    /**
     * 动态注入一段自定义 JS（同样受白名单闸门约束）。
     *
     * 示例：读取页面标题
     *   injectScript("document.title") { outcome ->
     *       if (outcome is JsOutcome.Success) Log.d("demo", outcome.raw ?: "")
     *   }
     *
     * 写脚本时的三条约束（S-14/S-15/S-16）：
     *   1. 只读 DOM，不发 XHR / fetch / WebSocket，不创建 Image 打点
     *   2. 不改 DOM、不点按钮、不填表单（模拟用户操作会带来账号风险）
     *   3. 用 ES5 语法，旧 WebView 内核（Chrome 60 级别）也能跑
     *
     * @param onResult 回调在主线程；raw 是 JS 返回值的 JSON 编码
     */
    fun injectScript(script: String, onResult: (JsOutcome) -> Unit) {
        runOnMain {
            val bridge = jsBridge
            if (webView == null || bridge == null) {
                onResult(JsOutcome.Error("NOT_SETUP"))
                return@runOnMain
            }
            if (!pageFinished) {
                onResult(JsOutcome.NotReady)
                return@runOnMain
            }
            bridge.runGated(script, config?.jsTimeoutMs ?: 10_000L) { onResult(it) }
        }
    }

    // ==================================================================
    // 清会话
    // ==================================================================

    /**
     * 一键清除登录态与浏览痕迹（S-12 / S-22）。
     *
     * 只清 WebView 侧，不动本地课表 —— 方案的删除语义要求两者分开：
     * 「删除课表不清除登录；清除登录不删除课表」。
     *
     * 典型调用点：设置页「清除登录」按钮、勾选了「退出时清除登录」时的 Activity.onDestroy()。
     */
    fun clearSession(onResult: ((CleanReport) -> Unit)? = null) {
        runOnMain {
            val wv = webView
            val entryUrl = config?.entryUrl

            if (wv == null || entryUrl.isNullOrBlank()) {
                val report = CleanReport.none()
                callbacks.onSessionCleared(report)
                onResult?.invoke(report)
                return@runOnMain
            }

            pageFinished = false
            importInFlight = false
            renderWaiter?.cancel()

            SessionCleaner.clear(wv, entryUrl) { report ->
                SafeLog.step(
                    "SESSION_CLEARED",
                    "cookiesEmpty" to report.cookiesVerifiedEmpty,
                    "allOk" to report.allOk
                )
                callbacks.onSessionCleared(report)
                onResult?.invoke(report)
            }
        }
    }

    // ==================================================================
    // 生命周期
    // ==================================================================

    /**
     * 释放 WebView。必须在 Activity.onDestroy() 里调用，否则 WebView 会持有
     * Activity 导致内存泄漏，且后台线程可能继续跑页面脚本。
     *
     * 注意：想连磁盘上的 Cookie 库一起删干净，请在 destroy() 之后再调用
     * SessionCleaner.purgeWebViewDiskData(context)（见 README「彻底清除」一节）。
     */
    fun destroy() {
        runOnMain {
            // 指纹探测线程一起收掉，避免 Activity 销毁后还挂着一个线程
            pinExecutor?.shutdownNow()
            pinExecutor = null
            releaseWebView()
        }
    }

    private fun releaseWebView() {
        // 取消所有排队中的轮询 / 超时任务
        mainHandler.removeCallbacksAndMessages(null)
        renderWaiter?.cancel()
        renderWaiter = null
        importInFlight = false
        pageFinished = false

        webView?.let { wv ->
            runCatching { wv.stopLoading() }
            // 先卸载页面再销毁：直接 destroy 有时会触发 WebView 内部 NPE
            runCatching { wv.loadUrl("about:blank") }
            (wv.parent as? ViewGroup)?.removeView(wv)
            runCatching { wv.removeAllViews() }
            runCatching { wv.destroy() }
        }
        webView = null
        jsBridge = null
    }

    // ==================================================================
    // 内部：WebViewClient 事件 → 回调 / UI
    // ==================================================================
    private val clientListener = object : CourseWebViewClient.Listener {

        override fun onStarted(host: String?) {
            pageFinished = false
            pageGeneration++
            importInFlight = false
            renderWaiter?.cancel()
            updateProgress(0)
            callbacks.onPageStarted(host)

            // R-02：进入一个新域名时复核指纹（同域名本会话只探一次）。
            // 不一致就停掉这次加载，并把会话清掉——不把登录页留给可能的中转人。
            if (host != null && host != lastVerifiedHost) {
                verifyPinThen(webView?.url, host) { proceed ->
                    if (!proceed) {
                        runCatching { webView?.stopLoading() }
                        clearSession()
                    }
                }
            }
        }

        override fun onFinished(host: String?) {
            pageFinished = true
            updateProgress(100)
            callbacks.onPageFinished(host)
        }

        override fun onBlocked(host: String?, rawUrl: String?, mainFrame: Boolean) {
            importInFlight = false
            callbacks.onBlockedNavigation(host, mainFrame)
            showBanner("已拦截非白名单访问：" + (host ?: "未知域名"))
            if (mainFrame) {
                showBlockedDialog(host, rawUrl)
            }
        }

        override fun onSslError(primaryCode: Int, host: String?) {
            importInFlight = false
            val failure = Failure.SslError(primaryCode, host)
            dispatchFailure(failure)
            showDialog("已中止访问", failure.userMessage())
        }

        override fun onLoadError(errorCode: Int, description: String?, host: String?) {
            pageFinished = false
            importInFlight = false
            val failure = Failure.LoadError(errorCode, description, host)
            dispatchFailure(failure)
            showDialog("页面加载失败", failure.userMessage())
        }

        override fun onHttpError(statusCode: Int, host: String?) {
            val failure = Failure.HttpError(statusCode, host)
            dispatchFailure(failure)
            showDialog("教务系统返回异常", failure.userMessage())
        }

        override fun onRenderProcessGone(didCrash: Boolean) {
            val failure = Failure.RenderProcessGone(didCrash)
            dispatchFailure(failure)
            // 当前 WebView 实例已不可用，必须销毁重建，否则下一次调用会崩
            releaseWebView()
            installWebView()
            loadEntry()
            showDialog("页面已重新加载", failure.userMessage())
        }
    }

    // ==================================================================
    // 内部：提示 UI
    // ==================================================================

    private fun updateProgress(progress: Int) {
        when {
            progress in 1..99 -> {
                progressBar.visibility = View.VISIBLE
                progressBar.progress = progress
                callbacks.onProgress(progress)
            }
            progress >= 100 -> {
                progressBar.progress = 100
                callbacks.onProgress(100)
                mainHandler.postDelayed({
                    runCatching { progressBar.visibility = View.GONE }
                }, 250L)
            }
        }
    }

    private fun showBanner(text: String) {
        banner.text = text
        banner.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideBannerTask)
        mainHandler.postDelayed(hideBannerTask, 6_000L)
    }

    /**
     * 内置弹窗（可通过 config.showBuiltInDialogs = false 关掉，交给宿主自己弹）。
     * 做了 3 秒去重：错误风暴时不会弹出一叠一模一样的对话框。
     */
    private fun showDialog(
        title: String,
        message: String,
        positiveText: String = "知道了",
        onPositive: (() -> Unit)? = null,
        negativeText: String? = null,
        onNegative: (() -> Unit)? = null
    ) {
        val cfg = config ?: return
        if (!cfg.showBuiltInDialogs) return

        val now = System.currentTimeMillis()
        if (message == lastDialogMessage && now - lastDialogAtMs < 3_000L) return
        lastDialogMessage = message
        lastDialogAtMs = now

        val activity = context.findActivity()
        if (activity == null || activity.isFinishing) {
            // 没有可用的 Activity（例如仅在 Application 上下文里创建）→ 退化为横幅
            showBanner(message)
            return
        }

        runCatching {
            AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(positiveText) { dialog, _ ->
                    dialog.dismiss()
                    onPositive?.invoke()
                }
                .apply {
                    if (negativeText != null) {
                        setNegativeButton(negativeText) { d, _ ->
                            d.dismiss()
                            onNegative?.invoke()
                        }
                    }
                }
                .show()
        }.onFailure { showBanner(message) }
    }

    /**
     * 白名单外的跳转提示。
     * 默认只给「知道了」；只有宿主显式 allowOpenInSystemBrowser = true 时，
     * 才提供「用系统浏览器打开」—— 让用户自己决定要不要离开应用（D12）。
     */
    private fun showBlockedDialog(host: String?, rawUrl: String?) {
        val cfg = config ?: return
        val canOpen = cfg.allowOpenInSystemBrowser &&
            !rawUrl.isNullOrBlank() &&
            rawUrl.startsWith("https://", ignoreCase = true)

        if (!canOpen) {
            showDialog(
                title = "已拦截跳转",
                message = "该链接指向 ${host ?: "站外域名"}，不在允许的教务域名内，已拦截。"
            )
            return
        }
        showDialog(
            title = "即将离开应用",
            message = "该链接指向 ${host ?: "站外域名"}，不在允许的教务域名内。可在系统浏览器中手动打开。",
            positiveText = "用浏览器打开",
            onPositive = { rawUrl?.let { openInSystemBrowser(it) } },
            negativeText = "取消"
        )
    }

    private fun openInSystemBrowser(url: String) {
        val activity = context.findActivity() ?: return
        runCatching {
            activity.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure { showBanner("没有可用的浏览器") }
    }

    // ==================================================================
    // 内部：证书指纹（R-02）
    // ==================================================================

    /**
     * 在工作线程做一次指纹校验，回到主线程回调。
     * @param onDone true = 可以继续加载/导入；false = 已判定不一致，调用方应停止
     */
    private fun verifyPinThen(url: String?, host: String?, onDone: (Boolean) -> Unit) {
        val verifier = pinVerifier
        val executor = pinExecutor
        val h = host ?: DomainWhitelist.hostOf(url)
        if (verifier == null || !verifier.isEnabled() || h == null || executor == null) {
            onDone(true)
            return
        }
        try {
            executor.execute {
                val verdict = runCatching { verifier.verify(h) }
                    .getOrElse { PinVerdict.Skipped("PIN_EXCEPTION") }
                mainHandler.post { onDone(handlePinVerdict(h, verdict)) }
            }
        } catch (t: RejectedExecutionException) {
            // 容器已销毁：不再做校验，也不阻断（此时也没有加载可阻断）
            onDone(true)
        }
    }

    /** 处理校验结论；返回 false 表示应阻断当前加载 */
    private fun handlePinVerdict(host: String, verdict: PinVerdict): Boolean = when (verdict) {
        is PinVerdict.FirstUse -> {
            SafeLog.step("PIN_FIRST_USE")
            lastVerifiedHost = host
            pinMismatchHost = null
            pendingCertInfo = null
            true
        }

        is PinVerdict.Matched -> {
            lastVerifiedHost = host
            pinMismatchHost = null
            pendingCertInfo = null
            true
        }

        is PinVerdict.Mismatch -> {
            pendingCertInfo = verdict.info
            pinMismatchHost = host
            lastVerifiedHost = null
            val failure = Failure.CertPinMismatch(host, verdict.info.issuerName())
            dispatchFailure(failure)
            showDialog(
                title = "证书指纹不一致",
                message = failure.userMessage(),
                positiveText = "先不访问",
                onPositive = { },
                negativeText = "确认是学校换证，更新指纹",
                onNegative = {
                    // 用户显式确认后覆盖指纹，并重新走一次入口加载
                    pinVerifier?.trust(verdict.info)
                    lastVerifiedHost = host
                    pinMismatchHost = null
                    pendingCertInfo = null
                    SafeLog.step("PIN_UPDATED")
                    loadEntry()
                }
            )
            false
        }

        is PinVerdict.Skipped -> {
            // 探测失败（校方拒绝 HEAD / 超时）不等于证书有问题：放行。
            // TLS 仍由系统信任库校验，这里不会让链路变成明文。
            if (verdict.reason != "PIN_DISABLED") SafeLog.warn("PIN_SKIPPED")
            lastVerifiedHost = host
            true
        }
    }

    /**
     * 清掉某个域名的指纹记录（宿主的"重新信任该校"入口用）。
     * 不传 host 就清当前页面域名。
     */
    fun forgetCertificatePin(host: String? = null) {
        runOnMain {
            val h = host ?: currentHost()
            pinVerifier?.forget(h)
            if (h != null && h == lastVerifiedHost) lastVerifiedHost = null
            SafeLog.step("PIN_FORGOTTEN")
        }
    }

    // ==================================================================
    // 内部：工具
    // ==================================================================

    private fun dispatchFailure(failure: Failure) {
        SafeLog.warn("FAILURE", "code" to failure.code)
        callbacks.onFailure(failure)
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private fun isDebuggable(): Boolean {
        return (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun Context.findActivity(): Activity? {
        var ctx: Context? = this
        while (ctx is ContextWrapper) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }

    // 便于宿主做 UA 切换时读取（不要用于拼接请求头）
    fun currentUserAgent(): String? = webView?.settings?.userAgentString

    private companion object {
        const val ASSET_DIR = "courseweb"

        /** 默认采集器资源名（= CourseWebViewConfig.extractorAssets 的默认值，保留备查） */
        const val EXTRACTOR_ASSET = "course_extractor.js"

        val COLOR_PRIMARY: Int = 0xFF4C8DFF.toInt()
        val COLOR_BANNER: Int = 0xF2B3261E.toInt()
    }
}
