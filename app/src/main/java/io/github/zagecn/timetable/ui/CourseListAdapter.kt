package io.github.zagecn.timetable.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.github.zagecn.timetable.databinding.ItemCourseRowBinding
import io.github.zagecn.timetable.model.Course
import io.github.zagecn.timetable.model.WeekFilter

/**
 * 课程列表适配器：用于"课程列表"底部弹层，是手动编辑/删除的入口。
 * 点击 = 修改，长按 = 删除。
 */
class CourseListAdapter(
    private val onClick: (Course) -> Unit,
    private val onLongClick: (Course) -> Unit
) : ListAdapter<Course, CourseListAdapter.CourseViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CourseViewHolder {
        val binding = ItemCourseRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return CourseViewHolder(binding)
    }

    override fun onBindViewHolder(holder: CourseViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class CourseViewHolder(
        private val binding: ItemCourseRowBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(course: Course) {
            binding.tvName.text = course.name

            val dayName = binding.root.resources.getStringArray(io.github.zagecn.timetable.R.array.weekday_names)
                .getOrNull((course.sessions.minOfOrNull { it.dayOfWeek } ?: 1) - 1)
                .orEmpty()
            val parts = ArrayList<String>()
            parts += dayName
            course.sessions.minByOrNull { it.startSlot }?.let { parts += "第${it.startSlot}-${it.endSlot}节" }
            parts += WeekFilter.weeksSummary(course)
            binding.tvMeta.text = parts.joinToString(" · ")

            val teacher = course.teacher
            val location = course.location
            val detail = listOfNotNull(teacher, location).filter { it.isNotBlank() }.joinToString(" · ")
            binding.tvDetail.text = detail
            binding.tvDetail.visibility = if (detail.isBlank()) android.view.View.GONE else android.view.View.VISIBLE

            binding.tvEdited.visibility = if (course.userEdited) android.view.View.VISIBLE else android.view.View.GONE

            binding.root.setOnClickListener { onClick(course) }
            binding.root.setOnLongClickListener {
                onLongClick(course)
                true
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<Course>() {
            override fun areItemsTheSame(oldItem: Course, newItem: Course): Boolean = oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: Course, newItem: Course): Boolean = oldItem == newItem
        }
    }
}
