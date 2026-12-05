package com.local.courseweb

import android.os.Handler
import android.os.SystemClock

/**
 * 「等页面真的渲染完」的实现（对应方案流程第 7 步、S-17）。
 *
 * 判定条件（必须同时满足）：
 *   1. document.readyState === 'complete'
 *   2. 出现课表关键节点（可关，见 requireScheduleNode）
 *   3. 连续 stableRounds 轮 DOM 指纹完全一致（默认 2 轮，即 600ms 内页面没变）
 *   4. 总耗时 < renderTimeoutMs（默认 15 秒）
 *
 * 为什么不能只用 onPageFinished：
 * 教务课表绝大多数是登录后 XHR 拉数据再渲染，onPageFinished 时表格还是空的。
 * 只等 onPageFinished 就注入，结果必然是空数据 —— 这是这类工具最常见的翻车点。
 */
internal class RenderWaiter(
    private val bridge: JsBridge,
    private val config: CourseWebViewConfig,
    private val handler: Handler
) {

    @Volatile
    private var cancelled = false

    private var lastFingerprint: String? = null
    private var stableCount = 0

    /** 页面跳转 / 取消导入时调用，让还在排队的轮询直接退出 */
    fun cancel() {
        cancelled = true
    }

    /**
     * @param onResult ready = 是否在超时前稳定；elapsedMs = 实际等待耗时
     */
    fun awaitStable(onResult: (ready: Boolean, elapsedMs: Long) -> Unit) {
        cancelled = false
        lastFingerprint = null
        stableCount = 0
        val startAt = SystemClock.elapsedRealtime()
        poll(startAt, onResult)
    }

    private fun poll(startAt: Long, onResult: (Boolean, Long) -> Unit) {
        if (cancelled) return

        val elapsed = SystemClock.elapsedRealtime() - startAt
        if (elapsed >= config.renderTimeoutMs) {
            SafeLog.warn("RENDER_TIMEOUT", "elapsedMs" to elapsed)
            onResult(false, elapsed)
            return
        }

        bridge.runAsset(PROBE_ASSET, "__cwProbe", "{}", PROBE_TIMEOUT_MS) { outcome ->
            if (cancelled) return@runAsset

            if (outcome !is JsOutcome.Success) {
                // 探针没跑成（页面正在跳转 / 脚本超时）不算失败，继续等下一轮
                scheduleNext(startAt, onResult)
                return@runAsset
            }

            val probe = bridge.toJsonObject(outcome.raw)
            val ready = probe?.optBoolean("ready", false) ?: false
            val fingerprint = probe?.optString("fingerprint").orEmpty()
            val hasNode = probe?.optBoolean("hasScheduleNode", false) ?: false

            val usable = ready && (!config.requireScheduleNode || hasNode)
            if (usable && fingerprint.isNotEmpty()) {
                if (fingerprint == lastFingerprint) stableCount++ else { lastFingerprint = fingerprint; stableCount = 1 }
            } else {
                lastFingerprint = fingerprint
                stableCount = 0
            }

            if (stableCount >= config.stableRounds) {
                val cost = SystemClock.elapsedRealtime() - startAt
                SafeLog.step("RENDER_STABLE", "elapsedMs" to cost)
                onResult(true, cost)
                return@runAsset
            }
            scheduleNext(startAt, onResult)
        }
    }

    private fun scheduleNext(startAt: Long, onResult: (Boolean, Long) -> Unit) {
        if (cancelled) return
        handler.postDelayed({ poll(startAt, onResult) }, config.renderPollIntervalMs)
    }

    companion object {
        const val PROBE_ASSET = "render_probe.js"
        private const val PROBE_TIMEOUT_MS = 2_500L
    }
}
