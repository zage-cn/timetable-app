package io.github.zagecn.timetable.ui

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import androidx.recyclerview.widget.RecyclerView

/**
 * 网格的几何参数：1 列时间 + 7 列星期。
 * 列宽固定（不随屏幕拉伸），整体放在 HorizontalScrollView 里横向滚动，
 * 这样窄屏手机也能看清课程名。
 */
data class GridMetrics(
    val timeColumnWidth: Int,
    val dayColumnWidth: Int,
    val rowHeight: Int,
    val gap: Int = 0
) {
    val totalWidth: Int get() = timeColumnWidth + dayColumnWidth * DAYS

    companion object {
        const val DAYS = 7
    }
}

/** 由 Adapter 提供每个课程块在网格坐标系里的矩形。 */
interface TimetableBoundsProvider {
    fun boundsFor(position: Int, totalWidth: Int): Rect?
    fun contentHeight(totalWidth: Int): Int
}

/**
 * 自适应高度的 RecyclerView：
 * 网格需要"7 天 × N 节"的完整高度，而不是一屏高度，所以在这里把高度算好再交给父布局，
 * 由外层 NestedScrollView 负责整体上下滚动。
 */
class TimetableRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    var heightProvider: ((Int) -> Int)? = null

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        val height = heightProvider?.invoke(width) ?: MeasureSpec.getSize(heightSpec)
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(height.coerceAtLeast(0), MeasureSpec.EXACTLY))
    }
}

/**
 * 把每个课程块按 Adapter 给的矩形绝对定位。
 *
 * 之所以不用 GridLayoutManager 的 spanSize：
 * GridLayoutManager 只支持"横向跨列"，课程天然是"纵向跨行"（第 1-2 节连上），
 * 用 spanSize 只能做到每格一个方块，跨节次的课会被切成两半。
 */
class TimetableLayoutManager : RecyclerView.LayoutManager() {

    /**
     * 宿主的 Adapter（必须由外部注入）。
     * 原因：RecyclerView.LayoutManager 没有公开的 getAdapter()，1.3.2 的公开 API 里只有
     * getItemCount()，所以 `adapter` 在 LayoutManager 内部拿不到，编译期就会报
     * "Unresolved reference 'adapter'"。这里改成显式注入，语义不变。
     */
    var hostAdapter: RecyclerView.Adapter<*>? = null

    override fun generateDefaultLayoutParams(): RecyclerView.LayoutParams =
        RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT)

    override fun canScrollVertically(): Boolean = false

    override fun canScrollHorizontally(): Boolean = false

    override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        detachAndScrapAttachedViews(recycler)
        val provider = hostAdapter as? TimetableBoundsProvider ?: return
        val totalWidth = width
        if (totalWidth <= 0) return

        for (position in 0 until itemCount) {
            val bounds = provider.boundsFor(position, totalWidth) ?: continue
            if (bounds.width() <= 0 || bounds.height() <= 0) continue

            val view = recycler.getViewForPosition(position)
            addView(view)

            val params = view.layoutParams as RecyclerView.LayoutParams
            val widthPx = (bounds.width() - params.leftMargin - params.rightMargin).coerceAtLeast(1)
            val heightPx = (bounds.height() - params.topMargin - params.bottomMargin).coerceAtLeast(1)
            view.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
            )
            layoutDecoratedWithMargins(view, bounds.left, bounds.top, bounds.right, bounds.bottom)
        }
    }
}
