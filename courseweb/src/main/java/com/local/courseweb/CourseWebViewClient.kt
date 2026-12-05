package com.local.courseweb

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.webkit.ClientCertRequest
import android.webkit.HttpAuthHandler
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream

/**
 * 导航与网络事件的唯一收口（对应 S-02、S-07、S-08、D12）。
 *
 * 三道防线：
 *   1. shouldOverrideUrlLoading：拦「用户点击 / 页面跳转」
 *   2. onPageStarted：拦「服务端 302 重定向」等不经过第 1 步的加载
 *   3. shouldInterceptRequest（可选）：拦住白名单外的子资源请求
 *
 * 另外这里还在页面切换时同步 JS 开关：只有白名单页面才允许 JS 处于开启状态，
 * 满足「仅白名单内域名才允许开启 JS」的要求。
 */
@SuppressLint("SetJavaScriptEnabled")
internal class CourseWebViewClient(
    private val whitelist: DomainWhitelist,
    private val config: CourseWebViewConfig,
    private val listener: Listener
) : WebViewClient() {

    interface Listener {
        fun onStarted(host: String?)
        fun onFinished(host: String?)
        fun onBlocked(host: String?, rawUrl: String?, mainFrame: Boolean)
        fun onSslError(primaryCode: Int, host: String?)
        fun onLoadError(errorCode: Int, description: String?, host: String?)
        fun onHttpError(statusCode: Int, host: String?)
        fun onRenderProcessGone(didCrash: Boolean)
    }

    // ------------------------------------------------------------------
    // 第一道防线：用户点击链接、JS 改 location、表单提交
    // ------------------------------------------------------------------
    override fun shouldOverrideUrlLoading(
        view: WebView,
        request: WebResourceRequest
    ): Boolean {
        val url = request.url?.toString()
        if (DomainWhitelist.isInternalUrl(url)) return false

        if (!whitelist.isAllowed(url)) {
            // 返回 true = 已处理（即拦截），WebView 不再加载
            listener.onBlocked(DomainWhitelist.hostOf(url), url, request.isForMainFrame)
            return true
        }
        return false
    }

    // ------------------------------------------------------------------
    // 第二道防线：不管怎么来的，主文档只要不是白名单就立刻停
    // ------------------------------------------------------------------
    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
        if (DomainWhitelist.isInternalUrl(url)) return

        if (!whitelist.isAllowed(url)) {
            view.stopLoading()
            // 非白名单页面：关掉 JS，即使有残留的页面脚本也无法继续执行
            view.settings.javaScriptEnabled = false
            listener.onBlocked(DomainWhitelist.hostOf(url), url, true)
            return
        }

        view.settings.javaScriptEnabled = true
        listener.onStarted(DomainWhitelist.hostOf(url))
    }

    override fun onPageFinished(view: WebView, url: String?) {
        // 非白名单页面不认为是「加载完成」，避免上层据此触发导入
        if (!whitelist.isAllowed(url)) return
        listener.onFinished(DomainWhitelist.hostOf(url))
    }

    /** 兜底同步：某些 SPA 用 pushState 改地址，不会走 onPageStarted */
    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
        if (DomainWhitelist.isInternalUrl(url)) return
        view.settings.javaScriptEnabled = whitelist.isAllowed(url)
    }

    // ------------------------------------------------------------------
    // S-02：证书错误一律 cancel，任何分支都不允许 proceed
    // ------------------------------------------------------------------
    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        handler.cancel()
        SafeLog.warn("SSL_CANCEL", "code" to error.primaryError)
        listener.onSslError(error.primaryError, DomainWhitelist.hostOf(error.url))
    }

    // ------------------------------------------------------------------
    // 可选：白名单外子资源也拦掉（默认关闭，见 config 注释）
    // ------------------------------------------------------------------
    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest
    ): WebResourceResponse? {
        if (!config.blockThirdPartySubresources) return null
        if (request.isForMainFrame) return null

        val url = request.url?.toString() ?: return null
        if (DomainWhitelist.isInternalUrl(url)) return null
        if (whitelist.isAllowed(url)) return null

        // 返回空响应 = 请求根本不会发出去，也不会在 Logcat 里留下 URL
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            ByteArrayInputStream(ByteArray(0))
        )
    }

    // ------------------------------------------------------------------
    // 异常回调
    // ------------------------------------------------------------------
    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceError
    ) {
        // 只关心主文档：单张图片挂掉不应该弹窗打断用户
        if (!request.isForMainFrame) return
        listener.onLoadError(
            error.errorCode,
            error.description?.toString(),
            DomainWhitelist.hostOf(request.url?.toString())
        )
    }

    override fun onReceivedHttpError(
        view: WebView,
        request: WebResourceRequest,
        errorResponse: WebResourceResponse
    ) {
        if (!request.isForMainFrame) return
        listener.onHttpError(
            errorResponse.statusCode,
            DomainWhitelist.hostOf(request.url?.toString())
        )
    }

    /** 不处理客户端证书：教务系统不用双向 TLS，一律拒绝 */
    override fun onReceivedClientCertRequest(view: WebView, request: ClientCertRequest) {
        request.cancel()
    }

    /** 不弹 401 认证框：账号密码只能输在学校页面里（S-09） */
    override fun onReceivedHttpAuthRequest(
        view: WebView,
        handler: HttpAuthHandler,
        host: String?,
        realm: String?
    ) {
        handler.cancel()
    }

    /**
     * 渲染进程被系统回收 / 崩溃。
     * 返回 true 表示「我自己处理」，避免系统直接把整个应用杀掉。
     * 必须销毁当前 WebView 实例（它已经不可用了），由容器重建。
     */
    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
        listener.onRenderProcessGone(detail.didCrash())
        return true
    }
}
