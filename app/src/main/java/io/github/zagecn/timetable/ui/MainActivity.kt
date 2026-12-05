package io.github.zagecn.timetable.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import io.github.zagecn.timetable.R
import io.github.zagecn.timetable.TimetableApp
import io.github.zagecn.timetable.databinding.ActivityMainBinding
import io.github.zagecn.timetable.security.AppIntegrity
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * 单 Activity + Fragment 架构。
 * 课表页（ScheduleFragment）承载网格、增删改、导入导出；
 * 抓取页（CourseWebActivity）独立一个 Activity，不在这里做。
 *
 * 审计 R-10：本 Activity 只承担桌面入口，**刻意不读 getIntent()**，
 * 不解析 data / extras，因此任意应用拉起它也无法注入参数或地址。
 * 以后若要支持"从浏览器分享链接导入"，必须在这里对 scheme / host / path 做白名单校验，
 * 绝不能把外部传入的地址直接交给 WebView。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Android 15 起系统强制边到边：先声明边到边，再由各页根视图吃掉系统栏内边距，
        // 否则标题会压在状态栏上、底部提示条会被手势条挡住。
        EdgeToEdge.setup(this)

        // 审计 R-05：签名自校验不通过时，不进入任何数据界面
        if (blockIfUntrusted()) return

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 默认只加载一次，避免旋转屏幕时重复 add Fragment
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.fragment_container, ScheduleFragment())
                .commit()
        }
    }

    /**
     * @return true 表示已判定不可信并弹窗退出，调用方应立即 return
     */
    private fun blockIfUntrusted(): Boolean {
        val result = (application as TimetableApp).integrity
        if (!AppIntegrity.isBlocking(result)) return false

        val reason = when (result) {
            is AppIntegrity.Result.Mismatch ->
                "当前安装包的签名与官方发布签名不一致，可能被重新打包或二次修改。"
            is AppIntegrity.Result.Error ->
                "无法读取当前安装包的签名信息（${result.detail}）。"
            else -> "安装包完整性校验未通过。"
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.integrity_blocked_title)
            .setMessage(getString(R.string.integrity_blocked_message, reason))
            .setCancelable(false)
            .setPositiveButton(R.string.integrity_blocked_exit) { _, _ -> finish() }
            .setOnDismissListener { finish() }
            .show()
        return true
    }
}
