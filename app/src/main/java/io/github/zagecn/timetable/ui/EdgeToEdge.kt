package io.github.zagecn.timetable.ui

import android.app.Activity
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePaddingRelative
import io.github.zagecn.timetable.R

/**
 * ============================================================================
 * 边到边（edge-to-edge）内边距适配
 * ============================================================================
 *
 * targetSdk 35 起，Android 15 会强制应用「边到边」：窗口铺满整屏，状态栏与导航栏
 * 变成浮在内容之上的两层。应用不自己处理 WindowInsets，标题就会顶到状态栏图标下面、
 * 底部提示条会被手势条压住。
 *
 * 这里取「系统上报的真实高度」和「最小留白」中较大的那个：
 *   · 系统正常上报 → 用真实高度，任何机型都能刚好避开状态栏/手势条；
 *   · 系统报 0（部分定制 ROM 会这样）→ 退回 dimens 里的最小留白，
 *     保证"上下不贴边"不依赖系统的上报行为。
 *
 * padding 不移动背景：根视图的背景色仍然铺满到屏幕边缘，只把内容收进中间，
 * 因此不会在顶部/底部出现突兀的空白带。
 */
object EdgeToEdge {

    /** 让窗口边到边，必须在 setContentView 之前调用 */
    fun setup(activity: Activity) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
    }

    /**
     * 给页面根视图补上系统栏内边距（保留其原有 padding），并消费这次 insets。
     *
     * @param root 页面根视图，左右与顶部一定处理
     * @param bottomInsetTarget 底部导航栏的高度加到该视图的 paddingBottom 上；
     *        传 null 表示加在根视图上。用于「背景要铺满到底、只有文字要抬起」的横条。
     * @param onBottomInset 每次拿到底部内边距时的回调（px），供悬浮按钮之类需要跟随抬升的控件使用
     */
    fun fitSystemBars(
        root: View,
        bottomInsetTarget: View? = null,
        onBottomInset: ((Int) -> Unit)? = null,
    ) {
        val res = root.resources
        val minTop = res.getDimensionPixelSize(R.dimen.edge_min_top)
        val minBottom = res.getDimensionPixelSize(R.dimen.edge_min_bottom)

        val baseStart = root.paddingStart
        val baseTop = root.paddingTop
        val baseEnd = root.paddingEnd
        val baseBottom = root.paddingBottom
        val target = bottomInsetTarget
        val targetBaseBottom = target?.paddingBottom ?: 0

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val topInset = maxOf(bars.top, minTop)
            val bottomInset = maxOf(bars.bottom, minBottom)

            view.updatePaddingRelative(
                start = baseStart + bars.left,
                top = baseTop + topInset,
                end = baseEnd + bars.right,
                bottom = baseBottom + if (target == null) bottomInset else 0
            )
            target?.updatePaddingRelative(bottom = targetBaseBottom + bottomInset)
            onBottomInset?.invoke(bottomInset)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(root)
    }
}
