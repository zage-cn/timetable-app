package io.github.zagecn.timetable.webimport

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import io.github.zagecn.timetable.R
import io.github.zagecn.timetable.TimetableApp
import io.github.zagecn.timetable.data.ScheduleRepository
import io.github.zagecn.timetable.databinding.ActivityCourseWebBinding
import io.github.zagecn.timetable.ui.EdgeToEdge
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.local.courseweb.CaptureMeta
import com.local.courseweb.CourseWebView
import com.local.courseweb.CourseWebViewConfig
import com.local.courseweb.DomainWhitelist
import com.local.courseweb.Failure
import com.local.courseweb.HostCertInfo
import com.local.courseweb.HostCertProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

/**
 * ============================================================================
 * 抓取页：把 B（WebView 容器）、C（提取脚本）、D（存储与展示）串起来的那一环
 * ============================================================================
 *
 * 入口：课表页工具栏「打开教务抓取课表」→ 本 Activity。
 *
 * 数据流（全程不出本机）：
 *   教务页面 DOM
 *     └─ C 脚本（kb_extractor.js）只读采集
 *         └─ 适配层（kb_adapter.js）转成容器契约，含 payload
 *             └─ B 容器（CourseWebView）：白名单闸门 → 证书指纹 → 渲染等待 → 体积/角色校验
 *                 └─ onImported(json)                          ← 【触发抓取的终点】
 *                     └─ KbImportCoordinator（Gson 解析 + 映射）  ← 【数据保存】
 *                         └─ CourseWebActivity.finish(RESULT_IMPORTED) ← 【跳转回课表页】
 *
 * 安全约束（沿用 B/C，一条都没放松）：
 *   · 只加载 https + 白名单域名；站外跳转由容器拦并提示
 *   · 证书指纹 TOFU 固定，指纹变化阻断加载与导入（R-02）
 *   · 不注入 addJavascriptInterface，数据只走 evaluateJavascript 回调
 *   · 地址栏常显当前域名，非教育域名入口需二次确认（R-04）
 *   · 导入完成后清会话 + 切后台超时自动清 + 下次启动清目录（R-03）
 */
class CourseWebActivity : AppCompatActivity() {

    companion object {
        /** 抓取并保存成功，MainActivity/ScheduleFragment 据此刷新课表 */
        const val RESULT_IMPORTED = 1001

        /** 页面加载完成后稍等一下再自动抓（容器内部还会再等 DOM 稳定） */
        private const val AUTO_IMPORT_DELAY_MS = 1_200L

        /** 清会话回调的兜底时间 */
        private const val CLEAR_FALLBACK_MS = 1_500L

        /**
         * 切到后台多久之后自动清会话（R-03）。
         * 取 60 秒：够用户在 "复制验证码 / 回微信看一眼通知" 之后回来继续，
         * 又不至于把登录态留到第二天。
         */
        private const val BACKGROUND_CLEAR_DELAY_MS = 60_000L

        fun newIntent(context: Context): Intent = Intent(context, CourseWebActivity::class.java)
    }

    private lateinit var binding: ActivityCourseWebBinding
    private val mainHandler = Handler(Looper.getMainLooper())

    private val appContainer by lazy { (application as TimetableApp).container }
    private val repository: ScheduleRepository get() = appContainer.repository
    private val importCoordinator by lazy { KbImportCoordinator(repository) }
    private val schoolEntryStore by lazy { SchoolEntryStore(this) }

    private var school: SchoolProfile? = null

    /** 进入课表页自动抓取（默认关：避免把 60 秒的导入频率额度浪费在登录页上） */
    private var autoImport: Boolean = false

    /** 每次主文档开始加载 +1，防止「上一次页面的自动抓取」落到新页面上 */
    private var pageGeneration: Int = 0
    private var autoTriedGeneration: Int = -1

    private var saving = false
    private var finished = false

    /** 本次抓取是不是「自动」发起的：自动失败要暂停自动，别把限流额度耗在登录页上 */
    private var autoAttempt = false

    /** R-03：切后台超时自动清会话（一次性任务，每次 onStop 重排） */
    private val backgroundClearTask = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        binding.courseWebView.clearSession { report ->
            if (report.allOk) toast(R.string.fetch_session_cleared_auto)
        }
    }

    // ------------------------------------------------------------------ 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 与课表页一致：声明边到边，再由根视图吃掉系统栏内边距，
        // 否则标题会被状态栏压住、网页底部会被手势条盖住。
        EdgeToEdge.setup(this)
        binding = ActivityCourseWebBinding.inflate(layoutInflater)
        setContentView(binding.root)
        EdgeToEdge.fitSystemBars(binding.root)

        setupToolbar()
        binding.tvNotice.text = getString(R.string.fetch_env_notice)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 先让 WebView 回退（教务页面层级很深），退到底再退出页面
                if (!binding.courseWebView.handleBackPress()) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        val saved = schoolEntryStore.read()
        if (saved == null) {
            // 决策 D1：不预置任何学校，首次进来先让用户填入口地址
            promptSchoolEntry(force = true)
        } else {
            school = saved
            startContainer(saved)
        }
    }

    override fun onStart() {
        super.onStart()
        // 用户回来了：取消待执行的自动清理，别把正在用的登录态清掉
        mainHandler.removeCallbacks(backgroundClearTask)
    }

    override fun onStop() {
        super.onStop()
        // R-03：切后台即开始计时，超时自动清会话（旋转屏幕等配置变更不算）
        if (!isChangingConfigurations) {
            mainHandler.postDelayed(backgroundClearTask, BACKGROUND_CLEAR_DELAY_MS)
        }
    }

    override fun onDestroy() {
        // B 模块要求：必须销毁，否则 WebView 持有 Activity，且页面脚本会继续跑
        binding.courseWebView.destroy()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 工具栏

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.inflateMenu(R.menu.menu_course_web)
        binding.toolbar.menu.findItem(R.id.action_auto_import)?.isChecked = autoImport
        binding.toolbar.menu.findItem(R.id.action_edu_only)?.isChecked = schoolEntryStore.isEduOnly()
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_auto_import -> {
                    autoImport = !autoImport
                    item.isChecked = autoImport
                    toast(
                        if (autoImport) R.string.fetch_auto_on else R.string.fetch_auto_off
                    )
                    true
                }

                R.id.action_reload -> {
                    binding.courseWebView.reload()
                    true
                }

                R.id.action_school_entry -> {
                    promptSchoolEntry(force = false)
                    true
                }

                R.id.action_clear_session -> {
                    clearSessionAndReport()
                    true
                }

                // R-04：「仅允许教育域名」开关，默认开启
                R.id.action_edu_only -> {
                    val next = !schoolEntryStore.isEduOnly()
                    schoolEntryStore.setEduOnly(next)
                    item.isChecked = next
                    toast(if (next) R.string.fetch_edu_only_on else R.string.fetch_edu_only_off)
                    if (next) warnIfCurrentSchoolNotEdu()
                    true
                }

                else -> false
            }
        }
    }

    // ------------------------------------------------------------------ 容器装配

    /**
     * 【整合对接点 ⑦】装配容器：白名单 / 提取器资源 / 回调。
     *
     * 提取器换成 C 模块的两个资源（脚本 + 适配层），其余安全项全部走 B 的默认值：
     * 证书错误一律 cancel、证书指纹 TOFU、文件访问关闭、混合内容禁止、多窗口禁止、
     * 第三方 Cookie 关闭……这些一个都没改，只在 CourseWebViewConfig 里补了三个
     * 「装什么脚本」的字段。
     */
    private fun startContainer(profile: SchoolProfile) {
        lifecycleScope.launch {
            // 学期总周数透传给提取脚本：脚本按这个值裁剪 weeks（页面写 1-20 而学校只上 18 周时不越界）
            val totalWeeks = runCatching { repository.load()?.meta?.term?.totalWeeks }
                .getOrNull()
                ?: 20

            val config = CourseWebViewConfig(
                entryUrl = profile.entryUrl,
                allowedHosts = profile.allowedHosts,
                allowSubdomains = true,
                // ↓↓↓ 与 C 模块对接的三行 ↓↓↓
                extractorAssets = listOf("kb_extractor.js", "kb_adapter.js"),
                extractorEntry = "__cwExtract",
                extractorOptions = mapOf("totalWeeks" to totalWeeks),
                // ↑↑↑ 其余字段保持 B 的默认（更保守的一侧） ↑↑↑
                // R-02：证书固定默认开启，指纹变化时容器会阻断加载与导入
                enableTofuPinning = true,
                enableDebugLog = false,
                showBuiltInImportButton = true,
                showBuiltInDialogs = true,
                refuseNonStudentRole = true
            )

            // setup() 对非法配置会直接抛异常；这里先自检，配置坏了就回到填写入口
            val error = config.validate()
            if (error != null) {
                toast("教务入口配置有误，请重新填写")
                schoolEntryStore.clear()
                school = null
                promptSchoolEntry(force = true)
                return@launch
            }

            binding.courseWebView.setup(config = config, callbacks = containerCallbacks)
            binding.courseWebView.loadEntry()
        }
    }

    private val containerCallbacks = object : CourseWebView.Callbacks {

        override fun onPageStarted(host: String?) {
            pageGeneration++
            autoTriedGeneration = -1
            // R-04：地址栏常显当前域名 —— 用户每跳一次都能看见自己在谁的页面上
            updateHostBar(host)
        }

        override fun onPageFinished(host: String?) {
            updateHostBar(host)
            // 【触发抓取 · 自动】仅在用户开启开关时尝试一次；
            // 真正的「等渲染稳定」由容器内部的 RenderWaiter 负责（最长 15 秒）
            if (!autoImport || saving || finished) return
            val generation = pageGeneration
            if (autoTriedGeneration == generation) return
            autoTriedGeneration = generation
            mainHandler.postDelayed({
                if (!isFinishing && !saving && generation == pageGeneration) {
                    autoAttempt = true
                    binding.courseWebView.importCurrentSchedule()
                }
            }, AUTO_IMPORT_DELAY_MS)
        }

        /** 【触发抓取 · 手动】按钮走容器内置的「导入课表」，最终都汇到这里 */
        override fun onImported(json: String, meta: CaptureMeta) {
            autoAttempt = false
            handleImported(json)
        }

        override fun onImportEmpty() {
            if (autoAttempt) {
                autoAttempt = false
                pauseAutoImport(R.string.fetch_auto_paused_empty)
            } else {
                toast(R.string.fetch_empty)
            }
        }

        override fun onFailure(failure: Failure) {
            if (autoAttempt) {
                autoAttempt = false
                pauseAutoImport(R.string.fetch_auto_paused_error)
            }
            // 文案统一来自 B 的 Failure，不在这里另写一套说法
            toast(failure.userMessage())
        }

        override fun onBlockedNavigation(host: String?, mainFrame: Boolean) {
            // 容器已弹提示条，这里不重复打断
        }
    }

    // ------------------------------------------------------------------ 保存 + 跳转

    /**
     * 【整合对接点 ⑧】收到课程 JSON：解析 → 加密入库 → 清会话 → 回到课表页。
     * 这里不允许出现任何网络调用（B 模块本身也没有网络出口）。
     */
    private fun handleImported(json: String) {
        if (saving) return
        saving = true
        toast(R.string.fetch_saving)

        lifecycleScope.launch {
            when (val outcome = importCoordinator.import(json, school)) {
                is KbImportCoordinator.Outcome.Saved -> {
                    val saved = outcome.result.document.courses.size
                    toast(getString(R.string.fetch_saved_result, saved, outcome.result.added, outcome.result.updated))
                    // 页面里没有校历：开学日期用的是本地设置，明确提醒一次（不阻断流程）
                    if (outcome.mapped.document.meta.warnings.any { it.code == "START_DATE_FILLED" }) {
                        toast(R.string.fetch_term_hint)
                    }
                    // R-03 落实点 ①：抓取完成即清会话，Cookie/Storage 不留在设备上
                    binding.courseWebView.clearSession { finishImported() }
                    // 兜底：Cookie 回调偶尔不回来时也要能回到课表页
                    mainHandler.postDelayed({ finishImported() }, CLEAR_FALLBACK_MS)
                }

                is KbImportCoordinator.Outcome.Empty -> {
                    saving = false
                    toast(outcome.message)
                }

                is KbImportCoordinator.Outcome.Failed -> {
                    saving = false
                    toast(outcome.message)
                }
            }
        }
    }

    /** 【跳转】带结果回课表页，由 ScheduleFragment 刷新 */
    private fun finishImported() {
        if (finished) return
        finished = true
        setResult(RESULT_IMPORTED)
        finish()
    }

    // ------------------------------------------------------------------ 会话

    /** 自动抓取失败一次就暂停，避免占掉 60 秒/单日 10 次的导入额度 */
    private fun pauseAutoImport(reasonRes: Int) {
        if (!autoImport) return
        autoImport = false
        binding.toolbar.menu.findItem(R.id.action_auto_import)?.isChecked = false
        toast(reasonRes)
    }

    private fun clearSessionAndReport() {
        toast(R.string.fetch_session_clearing)
        binding.courseWebView.clearSession { report ->
            toast(
                if (report.allOk) R.string.fetch_session_cleared else R.string.fetch_session_partial
            )
        }
    }

    // ------------------------------------------------------------------ 入口地址

    /**
     * 让用户填教务入口（D1：不预置学校）。
     *
     * 审计 R-04 之后这里分两步：
     *   第一步 输入地址，只做"必须是 https + 能解析出域名 + 符合教育域名策略"的硬校验；
     *   第二步 弹确认框，把 **目标域名 / 证书颁发者 / 指纹前缀 / 有效期** 摊给用户看，
     *          用户确认后才写入白名单。非教育域名会额外给一句警告。
     */
    private fun promptSchoolEntry(force: Boolean) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            hint = getString(R.string.fetch_entry_hint)
            setText(school?.entryUrl ?: "")
        }
        val wrapper = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.fetch_entry_title)
            .setMessage(R.string.fetch_entry_message)
            .setView(wrapper)
            .setCancelable(!force)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                confirmSchoolEntry(input.text?.toString()?.trim().orEmpty(), force)
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                if (force) finish()
            }
            .show()
    }

    /** 硬校验 → 探测证书 → 弹确认框 */
    private fun confirmSchoolEntry(url: String, force: Boolean) {
        val host = DomainWhitelist.hostOf(url)
        if (!url.startsWith("https://", ignoreCase = true) || host == null) {
            toast(R.string.fetch_entry_invalid)
            promptSchoolEntry(force)
            return
        }

        val isEdu = SchoolEntryStore.isEducationHost(host)
        // R-04：默认只允许教育域名。要录非教育域名，得先去菜单里关掉这个开关，
        // 关掉之后还会再弹一次带警告的确认框 —— 两次显式动作，降低被钓鱼站骗录的概率。
        if (schoolEntryStore.isEduOnly() && !isEdu) {
            toast(getString(R.string.fetch_entry_not_edu, host))
            promptSchoolEntry(force)
            return
        }

        toast(R.string.fetch_entry_probing)
        lifecycleScope.launch {
            // 只对 host 根路径发一个 HEAD，拿证书用；探测失败不阻断（下一步会提示"未取到"）
            val cert = withContext(Dispatchers.IO) { HostCertProbe.probe(host) }
            showEntryConfirmDialog(url, host, cert, force, nonEdu = !isEdu)
        }
    }

    private fun showEntryConfirmDialog(
        url: String,
        host: String,
        cert: HostCertInfo?,
        force: Boolean,
        nonEdu: Boolean
    ) {
        val text = buildString {
            append(getString(R.string.fetch_entry_confirm_host, host))
            if (cert != null) {
                append('\n').append(getString(R.string.fetch_entry_confirm_issuer, cert.issuerName()))
                append('\n').append(getString(R.string.fetch_entry_confirm_fingerprint, cert.fingerprintShort()))
                append('\n').append(getString(R.string.fetch_entry_confirm_expire, formatDate(cert.notAfterMs)))
            } else {
                append('\n').append(getString(R.string.fetch_entry_confirm_nocert))
            }
            if (nonEdu) {
                append('\n').append(getString(R.string.fetch_entry_confirm_non_edu))
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.fetch_entry_confirm_title)
            .setMessage(text)
            .setCancelable(!force)
            .setPositiveButton(R.string.fetch_entry_confirm_ok) { _, _ ->
                saveSchoolEntry(url, host)
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                if (school == null) promptSchoolEntry(force)
            }
            .show()
    }

    private fun saveSchoolEntry(url: String, host: String) {
        // 白名单 = 学校主域（派生）+ 入口域名本身
        val hosts = SchoolEntryStore.deriveHosts(url) + host
        val profile = SchoolProfile(entryUrl = url, allowedHosts = hosts)
        schoolEntryStore.save(profile)
        toast(R.string.fetch_saved)
        if (school == null) {
            school = profile
            startContainer(profile)
        } else {
            // 配置不可变，改入口后重建页面最稳
            recreate()
        }
    }

    private fun warnIfCurrentSchoolNotEdu() {
        val host = school?.entryUrl?.let { DomainWhitelist.hostOf(it) } ?: return
        if (!SchoolEntryStore.isEducationHost(host)) {
            toast(getString(R.string.fetch_edu_only_notice, host))
        }
    }

    // ------------------------------------------------------------------ 工具

    /** R-04：地址栏。只显示域名，不显示路径与查询串（避免 jsessionid 之类的凭证露在界面上） */
    private fun updateHostBar(host: String?) {
        val shown = host?.takeIf { it.isNotBlank() }
        binding.tvHost.text = if (shown == null) {
            getString(R.string.fetch_host_unknown)
        } else {
            val resId = if (SchoolEntryStore.isEducationHost(shown)) {
                R.string.fetch_host_edu
            } else {
                R.string.fetch_host_non_edu
            }
            getString(resId, shown)
        }
    }

    private fun formatDate(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    private fun toast(text: String) {
        if (!isFinishing) Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    private fun toast(resId: Int) {
        toast(getString(resId))
    }
}
