package com.local.courseweb

import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView

/**
 * 进度与「页面想要更多能力」的收口。
 *
 * 关键点：
 * 1. onConsoleMessage 直接 return true，把 WebView 的默认日志打点掐掉。
 *    否则页面里哪怕一句 console.log(password) 都会原样进 Logcat（S-25）。
 * 2. 摄像头 / 麦克风 / 定位等权限一律拒绝，教务系统用不到，开着就是攻击面。
 */
internal class CourseChromeClient(
    private val onProgress: (Int) -> Unit
) : WebChromeClient() {

    override fun onProgressChanged(view: WebView, newProgress: Int) {
        onProgress(newProgress)
    }

    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
        // 只记「有一条控制台消息、长度多少」，绝不记录内容
        if (SafeLog.enabled) {
            SafeLog.warn(
                "JS_CONSOLE",
                "level" to consoleMessage.messageLevel()?.name,
                "length" to (consoleMessage.message()?.length ?: 0)
            )
        }
        return true // true = 已处理，WebView 不再写日志
    }

    override fun onPermissionRequest(request: PermissionRequest) {
        request.deny()
    }

    override fun onGeolocationPermissionsShowPrompt(
        origin: String,
        callback: GeolocationPermissions.Callback
    ) {
        callback.invoke(origin, false, false)
    }
}
