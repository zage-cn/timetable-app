package com.local.courseweb

import android.annotation.SuppressLint
import android.os.Build
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView

/**
 * WebView 安全配置（对应方案 S-01 ~ S-05、S-26，R2 的 UA / 深色模式 / 多窗口）。
 *
 * 原则：**逐项显式设置**。WebView 每升级一版都可能新增默认开启的能力，
 * 「不设置」等于「跟随系统默认」，那就不可控了。
 */
internal object SecureWebViewFactory {

    @SuppressLint("SetJavaScriptEnabled")
    fun apply(webView: WebView, config: CourseWebViewConfig) {

        // S-26 / R-07：WebView 远程调试是**编译期常量**决定，不跟运行时配置走。
        // release 里 BuildConfig.DEBUG 恒为 false，即使有人为了排障把 enableDebugLog
        // 打开，chrome://inspect 也连不进来。
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG && config.enableDebugLog)

        webView.isHorizontalScrollBarEnabled = false
        webView.overScrollMode = View.OVER_SCROLL_NEVER

        webView.settings.apply {

            // ================= S-04 必需能力（教务系统依赖，必须开） =================
            javaScriptEnabled = true
            domStorageEnabled = true

            // ================= S-03 / S-08 一律关闭的高危能力 =================
            allowFileAccess = false                      // 禁止 file:// 读本地文件
            allowContentAccess = false                   // 禁止 content:// 读其他应用数据
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false          // 禁止 file 页面读其他 file
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false     // 禁止 file 页面发跨域请求
            setSupportMultipleWindows(false)             // 禁止 target=_blank 新窗口（R2：会丢会话）
            javaScriptCanOpenWindowsAutomatically = false
            mediaPlaybackRequiresUserGesture = true
            setGeolocationEnabled(false)                 // 教务不需要定位
            @Suppress("DEPRECATION")
            savePassword = false                         // 绝不保存密码
            saveFormData = false                         // 不保存表单内容（可能是账号）
            databaseEnabled = false                      // 不用 WebSQL
            // 整合修正：WebSettings.setAppCacheEnabled 已在 API 33 移除（AppCache 特性整体下线），
            // compileSdk 35 下该方法不存在。现代 WebView 已无 AppCache 可开，安全效果与原意一致。

            // ================= S-05 混合内容 =================
            // https 页面里的 http 资源一律不加载，避免降级攻击与内容篡改
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

            // ================= 渲染相关（只影响观感，不影响安全） =================
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            textZoom = 100
            cacheMode = WebSettings.LOAD_DEFAULT
            blockNetworkImage = false

            // 仅当宿主明确要求时覆盖 UA（方案细则 3：UA 切换要记进来源元数据）
            config.userAgentOverride?.let { userAgentString = it }
        }

        // Safe Browsing：拦截已知恶意站点（API 26+，默认开启，这里显式打开）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            webView.settings.safeBrowsingEnabled = true
        }
        // R2：禁止系统强制深色反色，避免页面配色被算法篡改导致识别异常
        // 整合修正：setForceDarkAllowed 是 @SystemApi（公开 SDK 里没有），改用公开的
        // setForceDark(FORCE_DARK_OFF)，语义相同：不让系统算法改页面配色。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            webView.settings.forceDark = WebSettings.FORCE_DARK_OFF
        }

        // 不接受 file:// 协议下的 Cookie（某些老漏洞会借这个通道注入会话）
        CookieManager.setAcceptFileSchemeCookies(false)

        CookieManager.getInstance().apply {
            // 登录必须依赖 Cookie，这里只能开；但退出时由 SessionCleaner 一键清干净
            setAcceptCookie(true)
            // 第三方 Cookie 默认关闭（方案 R2：仅在 SSO 确实需要时由用户开启）
            setAcceptThirdPartyCookies(webView, config.enableThirdPartyCookies)
        }
    }
}
