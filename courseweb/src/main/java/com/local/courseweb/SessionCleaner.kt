package com.local.courseweb

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewDatabase
import java.io.File

/**
 * 一键清除会话（对应 S-12、S-22、方案 2.1 第 14 项）。
 *
 * 清除范围：
 *   Cookie（含 session cookie）→ 回读校验
 *   WebStorage（localStorage / sessionStorage / IndexedDB）
 *   HTTP 缓存（磁盘 + 内存）
 *   历史记录、表单数据、SSL 例外记录
 *   WebViewDatabase 里的 HTTP 认证账号缓存
 *
 * 注意顺序：先加载 about:blank 把当前页面「卸载」掉，再清 Cookie。
 * 否则页面还在跑，清完 Cookie 它可能立刻又写回去。
 */
object SessionCleaner {

    /**
     * @param entryUrl 用来回读校验的地址（一般是教务入口域名）
     * @param onResult 回调在主线程，报告逐项结果
     */
    fun clear(webView: WebView, entryUrl: String, onResult: (CleanReport) -> Unit) {
        // 1. 卸载当前页面
        runCatching { webView.stopLoading() }
        runCatching { webView.loadUrl("about:blank") }

        // 2. 同步可清的：历史 / 表单 / SSL 例外 / 缓存
        runCatching { webView.clearHistory() }
        runCatching { webView.clearFormData() }
        runCatching { webView.clearSslPreferences() }
        val cacheCleared = runCatching { webView.clearCache(true) }.isSuccess

        // 3. WebStorage：同步 API，进程内所有页面的 localStorage 一起清空
        val webStorageCleared = runCatching { WebStorage.getInstance().deleteAllData() }.isSuccess

        // 4. WebView 自己的数据库（HTTP 认证缓存、旧版表单库）
        var formDataCleared = true
        runCatching {
            val db = WebViewDatabase.getInstance(webView.context)
            db.clearHttpAuthUsernamePassword()
            db.clearFormData()
        }.onFailure { formDataCleared = false }

        // 5. Cookie：异步 API，最后做，做完立刻回读校验
        val cookieManager = CookieManager.getInstance()
        runCatching { cookieManager.setAcceptCookie(true) }

        runCatching {
            cookieManager.removeSessionCookies {
                cookieManager.removeAllCookies {
                    // flush 很关键：不 flush 时 Cookie 可能还在内存里没落盘，重启后又回来
                    cookieManager.flush()

                    val residual = cookieManager.getCookie(entryUrl)
                    val verifiedEmpty = residual.isNullOrEmpty()
                    if (!verifiedEmpty) {
                        // 只记结论，不记 Cookie 内容
                        SafeLog.warn("COOKIE_RESIDUAL")
                    }
                    onResult(
                        CleanReport(
                            cookiesVerifiedEmpty = verifiedEmpty,
                            webStorageCleared = webStorageCleared,
                            cacheCleared = cacheCleared,
                            historyCleared = true,
                            formDataCleared = formDataCleared
                        )
                    )
                }
            }
        }.onFailure {
            onResult(
                CleanReport(
                    cookiesVerifiedEmpty = false,
                    webStorageCleared = webStorageCleared,
                    cacheCleared = cacheCleared,
                    historyCleared = false,
                    formDataCleared = formDataCleared
                )
            )
        }
    }

    /**
     * 深度清理磁盘残留（`app_webview` 目录：Cookie 库、Local Storage、Service Worker、GPUCache…）。
     *
     * ⚠️ 必须在 WebView 已经 destroy、且进程即将退出（或下次启动前）时调用。
     * 进程内还有 WebView 活着时删这个目录，会导致后续 WebView 初始化异常。
     *
     * 建议调用点：`Activity.onDestroy()`（已 destroy 容器）或用户点「彻底清除并退出」。
     */
    fun purgeWebViewDiskData(context: Context): Boolean {
        return try {
            val dir = File(context.applicationInfo.dataDir, "app_webview")
            if (!dir.exists()) true else dir.deleteRecursively()
        } catch (t: Throwable) {
            false
        }
    }
}
