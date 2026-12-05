package io.github.zagecn.timetable.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Rect
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import io.github.zagecn.timetable.databinding.ItemCourseBlockBinding
import io.github.zagecn.timetable.model.Course
import io.github.zagecn.timetable.model.CourseBlock
import io.github.zagecn.timetable.model.TimeSlot

/**
 * 课表网格适配器：一项 = 一个课程块（某门课在某天的某段节次）。
 *
 * 它同时是 [TimetableBoundsProvider]，告诉 [TimetableLayoutManager] 每一块画在哪、多大，
 * UI 层因此不需要在 Fragment 里手写任何坐标计算。
 */
class ScheduleGridAdapter(
    private val metrics: GridMetrics,
    private val onBlockClick: (CourseBlock) -> Unit
) : RecyclerView.Adapter<ScheduleGridAdapter.BlockViewHolder>(), TimetableBoundsProvider {

    private val blocks = ArrayList<CourseBlock>()
    private var slotCount: Int = 12

    @SuppressLint("NotifyDataSetChanged")
    fun submit(timeSlots: List<TimeSlot>, newBlocks: List<CourseBlock>) {
        slotCount = (timeSlots.maxOfOrNull { it.index } ?: 12).coerceAtLeast(1)
        blocks.clear()
        blocks.addAll(newBlocks)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = blocks.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BlockViewHolder {
        val binding = ItemCourseBlockBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return BlockViewHolder(binding)
    }

    override fun onBindViewHolder(holder: BlockViewHolder, position: Int) {
        holder.bind(blocks[position])
    }

    // ------------------------------------------------------- TimetableBoundsProvider

    override fun boundsFor(position: Int, totalWidth: Int): Rect? {
        val block = blocks.getOrNull(position) ?: return null
        if (block.dayOfWeek !in 1..GridMetrics.DAYS) return null
        if (block.startSlot < 1 || block.startSlot > slotCount) return null

        val left = metrics.timeColumnWidth + (block.dayOfWeek - 1) * metrics.dayColumnWidth
        val top = (block.startSlot - 1) * metrics.rowHeight
        return Rect(
            left + metrics.gap,
            top + metrics.gap,
            left + metrics.dayColumnWidth - metrics.gap,
            top + block.span * metrics.rowHeight - metrics.gap
        )
    }

    override fun contentHeight(totalWidth: Int): Int = slotCount * metrics.rowHeight

    inner class BlockViewHolder(
        private val binding: ItemCourseBlockBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(block: CourseBlock) {
            val color = CourseColors.of(block.course)
            binding.root.setCardBackgroundColor(ColorUtils.setAlphaComponent(color, 28))
            binding.accent.setBackgroundColor(color)
            binding.tvName.text = block.course.name
            binding.tvName.setTextColor(darken(color))

            val location = block.session.location ?: block.course.location
            binding.tvLocation.isVisible = !location.isNullOrBlank()
            binding.tvLocation.text = location.orEmpty()
            binding.tvLocation.setTextColor(darken(color))

            binding.tvSlot.text = buildString {
                append("第")
                append(block.startSlot)
                if (block.endSlot > block.startSlot) {
                    append('-')
                    append(block.endSlot)
                }
                append("节")
            }
            binding.tvSlot.setTextColor(ColorUtils.setAlphaComponent(darken(color), 160))

            binding.root.setOnClickListener { onBlockClick(block) }
        }

        private fun darken(color: Int): Int = ColorUtils.blendARGB(color, Color.BLACK, 0.45f)
    }
}

/** 课程配色：优先用课程自带 #RRGGBB，否则按 id 哈希取稳定色。 */
internal object CourseColors {

    private val PALETTE = intArrayOf(
        Color.parseColor("#4C8DFF"),
        Color.parseColor("#2FB58A"),
        Color.parseColor("#F2994A"),
        Color.parseColor("#9B6BFF"),
        Color.parseColor("#E45C7B"),
        Color.parseColor("#3AA6B9"),
        Color.parseColor("#8D6E63"),
        Color.parseColor("#5C7CFA")
    )

    fun of(course: Course): Int {
        val hex = course.color
        if (hex != null && hex.matches(Regex("^#[0-9a-fA-F]{6}$"))) {
            runCatching { return Color.parseColor(hex) }
        }
        val hash = (course.id.hashCode() and 0x7FFFFFFF)
        return PALETTE[hash % PALETTE.size]
    }
}
