package io.github.zagecn.timetable.model

/**
 * Validator：只判定与标记，不修改业务语义。
 *
 * normalize() 负责"把数据收敛到契约允许的形态"（补 id、排序周次、补时间、限幅），
 * validate() 负责按 6.4 的不变式逐条检查，返回给 UI 决定是否放行。
 */
object ScheduleValidator {

    private val BLOCKING_CODES = setOf(
        "SCHEMA_TOO_NEW", "EMPTY_NAME", "NO_SESSION", "BAD_DAY", "BAD_SLOT",
        "BAD_WEEKS", "BAD_TIME", "DUPLICATE", "NO_TIME_SLOT", "BAD_START_DATE"
    )

    data class Violation(val code: String, val message: String, val courseId: String? = null)

    data class Report(val violations: List<Violation> = emptyList()) {
        val isValid: Boolean get() = violations.isEmpty()
        val blocking: List<Violation> get() = violations.filter { it.code in BLOCKING_CODES }
    }

    data class Conflict(
        val dayOfWeek: Int,
        val slotRange: IntRange,
        val first: Course,
        val second: Course
    )

    // ------------------------------------------------------------------ normalize

    fun normalize(document: ScheduleDocument): ScheduleDocument {
        val term = document.meta.term.copy(totalWeeks = document.meta.term.totalWeeks.coerceIn(1, 30))
        val slots = document.timeSlots.sortedBy { it.index }.ifEmpty { TimeSlotTemplates.standard12() }
        val slotMap = slots.associateBy { it.index }
        val maxSlot = slots.maxOf { it.index }
        val warnings = ArrayList(document.meta.warnings)
        val courses = ArrayList<Course>(document.courses.size)

        for (course in document.courses) {
            if (course.name.isBlank()) {
                warnings += ParseWarning("EMPTY_NAME", "存在课程名为空的条目，已忽略", course.id)
                continue
            }
            val sessions = ArrayList<Session>(course.sessions.size)
            for (session in course.sessions) {
                val start = session.startSlot.coerceIn(1, maxSlot)
                val end = session.endSlot.coerceIn(start, maxSlot)
                val weeks = session.weeks.filter { it in 1..term.totalWeeks }.distinct().sorted()
                if (weeks.isEmpty()) {
                    warnings += ParseWarning(
                        "SESSION_WEEKS_EMPTY",
                        "《${course.name}》有一条上课时间缺少有效周次，已忽略",
                        course.id
                    )
                    continue
                }
                sessions += session.copy(
                    startSlot = start,
                    endSlot = end,
                    weeks = weeks,
                    weekParity = detectParity(weeks),
                    startTime = session.startTime ?: slotMap[start]?.start,
                    endTime = session.endTime ?: slotMap[end]?.end
                )
            }
            if (sessions.isEmpty()) {
                warnings += ParseWarning("COURSE_WITHOUT_SESSION", "《${course.name}》没有有效上课时间，已忽略", course.id)
                continue
            }
            val id = CourseIdFactory.courseId(term.termName, course.name, course.teacher, sessions)
            val withIds = sessions.map { it.copy(sessionId = CourseIdFactory.sessionId(id, it.dayOfWeek, it.startSlot)) }
            courses += course.copy(id = id, sessions = withIds)
        }

        return document.copy(
            schemaVersion = SCHEMA_VERSION,
            meta = document.meta.copy(term = term, warnings = warnings),
            timeSlots = slots,
            courses = courses
        )
    }

    private fun detectParity(weeks: List<Int>): String = when {
        weeks.isEmpty() -> "all"
        weeks.all { it % 2 == 1 } -> "odd"
        weeks.all { it % 2 == 0 } -> "even"
        else -> "all"
    }

    // ------------------------------------------------------------------- validate

    fun validate(document: ScheduleDocument): Report {
        val violations = ArrayList<Violation>()
        if (document.schemaVersion > SCHEMA_VERSION) {
            violations += Violation(
                "SCHEMA_TOO_NEW",
                "文件 schemaVersion=${document.schemaVersion} 高于当前支持版本 $SCHEMA_VERSION"
            )
        }
        val total = document.meta.term.totalWeeks
        if (total !in 1..30) violations += Violation("BAD_TOTAL_WEEKS", "总周数应在 1..30，当前为 $total")
        if (TermClock.parseDate(document.meta.term.startDate) == null) {
            violations += Violation("BAD_START_DATE", "开学日期不是合法日期：${document.meta.term.startDate}")
        }

        val slotIndexes = document.timeSlots.map { it.index }.toSet()
        if (slotIndexes.isEmpty()) violations += Violation("NO_TIME_SLOT", "缺少节次时间表")

        val seenKeys = HashSet<String>()
        for (course in document.courses) {
            if (course.name.isBlank()) violations += Violation("EMPTY_NAME", "存在课程名为空的条目", course.id)
            if (course.sessions.isEmpty()) violations += Violation("NO_SESSION", "《${course.name}》没有上课时段", course.id)

            val anchor = course.sessions.minWithOrNull(compareBy({ it.dayOfWeek }, { it.startSlot }))
            val businessKey = listOf(
                course.name,
                course.teacher ?: "",
                (anchor?.dayOfWeek ?: 0).toString(),
                (anchor?.startSlot ?: 0).toString(),
                anchor?.weeks?.joinToString(",") ?: ""
            ).joinToString("|")
            if (!seenKeys.add(businessKey)) {
                violations += Violation("DUPLICATE", "《${course.name}》存在重复条目", course.id)
            }

            for (session in course.sessions) {
                val label = "《${course.name}》第${session.dayOfWeek}天第${session.startSlot}节"
                if (session.dayOfWeek !in 1..7) {
                    violations += Violation("BAD_DAY", "$label 的星期不在 1..7", course.id)
                }
                if (session.startSlot > session.endSlot) {
                    violations += Violation("BAD_SLOT", "$label 的开始节次大于结束节次", course.id)
                }
                if (slotIndexes.isNotEmpty() &&
                    (session.startSlot !in slotIndexes || session.endSlot !in slotIndexes)
                ) {
                    violations += Violation("BAD_SLOT", "$label 的节次不在节次时间表内", course.id)
                }
                val weeksBad = session.weeks.isEmpty() ||
                    session.weeks != session.weeks.distinct().sorted() ||
                    session.weeks.any { it !in 1..total }
                if (weeksBad) {
                    violations += Violation("BAD_WEEKS", "$label 的周次不是升序去重且在 1..$total 内", course.id)
                }
                val start = session.startTime
                val end = session.endTime
                if (start != null && end != null && start >= end) {
                    violations += Violation("BAD_TIME", "$label 的开始时间不早于结束时间", course.id)
                }
            }
        }
        return Report(violations)
    }

    // ------------------------------------------------------------------- conflicts

    private data class Cell(val course: Course, val session: Session)

    /**
     * 同一天、节次重叠、周次有交集的两门不同课程 = 冲突（6.4 第 8 条）。
     * [week] 为空表示按"任意周重叠"判定；否则只看指定周。
     */
    fun findConflicts(document: ScheduleDocument, week: Int? = null): List<Conflict> {
        val cells = ArrayList<Cell>()
        document.courses.forEach { course -> course.sessions.forEach { cells += Cell(course, it) } }

        val conflicts = ArrayList<Conflict>()
        for (i in cells.indices) {
            for (j in i + 1 until cells.size) {
                val a = cells[i]
                val b = cells[j]
                if (a.course.id == b.course.id) continue
                if (a.session.dayOfWeek != b.session.dayOfWeek) continue
                val slotOverlap = a.session.startSlot <= b.session.endSlot && b.session.startSlot <= a.session.endSlot
                if (!slotOverlap) continue
                val weekOverlap = if (week == null) {
                    a.session.weeks.any { it in b.session.weeks }
                } else {
                    week in a.session.weeks && week in b.session.weeks
                }
                if (!weekOverlap) continue
                conflicts += Conflict(
                    dayOfWeek = a.session.dayOfWeek,
                    slotRange = maxOf(a.session.startSlot, b.session.startSlot)..minOf(a.session.endSlot, b.session.endSlot),
                    first = a.course,
                    second = b.course
                )
            }
        }
        return conflicts
    }
}
