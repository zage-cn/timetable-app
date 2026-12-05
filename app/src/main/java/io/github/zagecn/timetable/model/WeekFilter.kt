package io.github.zagecn.timetable.model

/** 周次展示模式：全部跟随所选周次；单/双周固定按奇偶周排布展示。 */
enum class ParityMode { ALL, ODD, EVEN }

/**
 * 渲染用的一节课：一个 session 在网格上占一个矩形块。
 * 只由 WeekFilter 生成，UI 只读。
 */
data class CourseBlock(
    val course: Course,
    val session: Session,
    val dayOfWeek: Int,
    val startSlot: Int,
    val endSlot: Int
) {
    val span: Int get() = (endSlot - startSlot + 1).coerceAtLeast(1)

    val sortedWeeks: List<Int> get() = session.weeks
}

object WeekFilter {

    /**
     * 取当前要渲染的课程块。
     *
     * · [ParityMode.ALL]：显示 weeks 包含 [week] 的课程（跟随所选周次）。
     * · [ParityMode.ODD]：忽略周次号，显示"任何奇数周会上"的课程，即单周课表。
     * · [ParityMode.EVEN]：同理，展示双周课表。
     *
     * 单/双周模式存在的意义：学生常需要固定查看"单周长什么样、双周长什么样"，
     * 而不是每次翻到具体某一周。
     */
    fun blocks(document: ScheduleDocument, week: Int, parity: ParityMode): List<CourseBlock> {
        val predicate: (Session) -> Boolean = when (parity) {
            ParityMode.ALL -> ({ session: Session -> week in session.weeks })
            ParityMode.ODD -> ({ session: Session -> session.weeks.any { it % 2 == 1 } })
            ParityMode.EVEN -> ({ session: Session -> session.weeks.any { it % 2 == 0 } })
        }
        val result = ArrayList<CourseBlock>()
        for (course in document.courses) {
            for (session in course.sessions) {
                if (session.dayOfWeek !in 1..7) continue
                if (!predicate(session)) continue
                result += CourseBlock(course, session, session.dayOfWeek, session.startSlot, session.endSlot)
            }
        }
        return result.sortedWith(compareBy({ it.dayOfWeek }, { it.startSlot }, { it.course.name }))
    }

    /** 课程在列表里的周次摘要，例如“1-16周(单)”。 */
    fun weeksSummary(course: Course): String {
        val weeks = course.sessions.flatMap { it.weeks }.distinct().sorted()
        if (weeks.isEmpty()) return "周次未填写"
        val parity = when {
            weeks.all { it % 2 == 1 } -> "odd"
            weeks.all { it % 2 == 0 } -> "even"
            else -> "all"
        }
        return WeekTextParser.format(weeks, parity) + "周"
    }
}
