package io.github.zagecn.timetable

import android.app.Application
import io.github.zagecn.timetable.data.AppContainer
import io.github.zagecn.timetable.security.AppIntegrity
import com.local.courseweb.SessionCleaner

class TimetableApp : Application() {

    lateinit var container: AppContainer
        private set

    /** 启动时的签名自校验结论（审计 R-05），由 MainActivity 决定是否放行 */
    var integrity: AppIntegrity.Result = AppIntegrity.Result.Unknown
        private set

    override fun onCreate() {
        super.onCreate()

        // ------------------------------------------------------------------
        // 审计 R-03：WebView 会话数据的"启动即清"。
        //
        // Cookie 库、Local Storage、IndexedDB 都落在 /data/data/<pkg>/app_webview，
        // WebView 不提供让它们加密落盘的开关，所以策略改成"不跨进程存活"：
        // 进程刚起来、还没有任何 WebView 实例时把整个目录删掉，这是唯一安全的时机
        // （此时删不会破坏运行中的 WebView，也不会让下一个 WebView 初始化异常）。
        // 配合 CourseWebActivity 的"导入后清 + 切后台超时清"，登录态不会留到下次启动。
        // ------------------------------------------------------------------
        runCatching { SessionCleaner.purgeWebViewDiskData(this) }

        container = AppContainer(this)
        integrity = AppIntegrity.verify(this)
    }
}
