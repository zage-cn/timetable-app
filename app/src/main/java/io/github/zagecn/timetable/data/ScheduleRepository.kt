package io.github.zagecn.timetable.data

import io.github.zagecn.timetable.model.Course
import io.github.zagecn.timetable.model.ScheduleDocument
import io.github.zagecn.timetable.model.ScheduleMeta
import io.github.zagecn.timetable.model.ScheduleValidator
import io.github.zagecn.timetable.model.SourceMeta
import io.github.zagecn.timetable.model.TermClock
import io.github.zagecn.timetable.model.TermMeta
import io.github.zagecn.timetable.model.TimeSlot
import io.github.zagecn.timetable.model.TimeSlotTemplates
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate

/** 导入合并结果的统计，用于给用户一句"导入了什么"的反馈。 */
data class ImportResult(
    val document: ScheduleDocument,
    val added: Int,
    val updated: Int,
    val keptEdited: Int,
    val retained: Int,
    val termChanged: Boolean
)

/**
 * 领域仓库：UI 只跟它打交道，不直接碰文件、不直接碰加密。
 *
 * 所有"读-改-写"都在同一把 Mutex 内完成，避免连点保存造成后写覆盖先写。
 */
class ScheduleRepository(
    private val store: ScheduleStore,
    private val settingsStore: SettingsStore
) {

    private val writeLock = Mutex()

    // ---------------------------------------------------------------- 读取

    suspend fun load(): ScheduleDocument? = store.read()

    suspend fun loadUiSettings(): UiSettings = settingsStore.read()

    suspend fun saveUiSettings(settings: UiSettings) = settingsStore.write(settings)

    /** 首次启动的空文档（不落盘，用户真正添加课程时才写）。 */
    fun emptyDocument(today: LocalDate = LocalDate.now()): ScheduleDocument =
        ScheduleValidator.normalize(
            ScheduleDocument(meta = defaultMeta(today), timeSlots = TimeSlotTemplates.standard12())
        )

    fun defaultMeta(today: LocalDate = LocalDate.now()): ScheduleMeta {
        val monday = TermClock.mondayOf(today)
        val year = monday.year
        val month = monday.monthValue
        val academicYear = if (month >= 8) "$year-${year + 1}" else "${year - 1}-$year"
        val firstTerm = month >= 8 || month == 1
        return ScheduleMeta(
            source = SourceMeta(systemType = "custom"),
            term = TermMeta(
                academicYear = academicYear,
                termNo = if (firstTerm) 1 else 2,
                termName = academicYear + "学年第" + (if (firstTerm) "一" else "二") + "学期",
                startDate = monday.toString(),
                totalWeeks = 20
            ),
            confidence = 1.0,
            strategy = "manual"
        )
    }

    // ---------------------------------------------------------------- 写入

    suspend fun save(document: ScheduleDocument): ScheduleDocument = writeLock.withLock {
        val normalized = ScheduleValidator.normalize(document)
        store.write(normalized)
        normalized
    }

    /**
     * 新增或修改一门课。
     * [originalId] 传原课程 id：用户把课程改名后业务键变化、id 会重算，
     * 必须按旧 id 先删掉旧条目，否则会变成两条。
     */
    suspend fun upsertCourse(course: Course, originalId: String? = null): ScheduleDocument =
        writeLock.withLock {
            val current = store.read() ?: emptyDocument()
            val courses = current.courses.toMutableList()
            val targetId = originalId ?: course.id
            val index = courses.indexOfFirst { it.id == targetId }
            if (index >= 0) courses[index] = course else courses.add(course)
            val next = ScheduleValidator.normalize(current.copy(courses = courses))
            store.write(next)
            next
        }

    suspend fun deleteCourse(courseId: String): ScheduleDocument = writeLock.withLock {
        val current = store.read() ?: emptyDocument()
        val next = ScheduleValidator.normalize(current.copy(courses = current.courses.filterNot { it.id == courseId }))
        store.write(next)
        next
    }

    /**
     * 一键清空课表。删除是同步且可验证的（S-22）：
     * 写完立刻回读一次，只有确认读不到才算成功。
     */
    suspend fun clearAll(): Boolean = writeLock.withLock {
        store.clear()
        store.read() == null
    }

    suspend fun updateTerm(termName: String, startDate: String, totalWeeks: Int): ScheduleDocument =
        writeLock.withLock {
            val current = store.read() ?: emptyDocument()
            val term = current.meta.term.copy(
                termName = termName.trim().ifBlank { current.meta.term.termName },
                startDate = startDate,
                totalWeeks = totalWeeks.coerceIn(1, 30)
            )
            val next = ScheduleValidator.normalize(current.copy(meta = current.meta.copy(term = term)))
            store.write(next)
            next
        }

    suspend fun updateTimeSlots(slots: List<TimeSlot>): ScheduleDocument = writeLock.withLock {
        val current = store.read() ?: emptyDocument()
        val next = ScheduleValidator.normalize(current.copy(timeSlots = slots))
        store.write(next)
        next
    }

    /**
     * 导入。合并策略对齐决策 D3：
     * · 未编辑条目按导入内容更新；
     * · `userEdited = true` 的条目一律不动（手改的数据最贵）；
     * · 库里存在但导入文件里没有的条目保留（宁可多不可丢，用户可手动删）。
     */
    suspend fun importDocument(incoming: ScheduleDocument, replaceAll: Boolean): ImportResult =
        writeLock.withLock {
            val existing = store.read()
            val normalized = ScheduleValidator.normalize(incoming)

            if (existing == null || replaceAll) {
                store.write(normalized)
                return@withLock ImportResult(
                    document = normalized,
                    added = normalized.courses.size,
                    updated = 0,
                    keptEdited = 0,
                    retained = 0,
                    termChanged = existing != null && existing.meta.term.termName != normalized.meta.term.termName
                )
            }

            val merged = LinkedHashMap<String, Course>()
            existing.courses.forEach { merged[it.id] = it }
            var added = 0
            var updated = 0
            var keptEdited = 0
            for (course in normalized.courses) {
                val old = merged[course.id]
                when {
                    old == null -> {
                        merged[course.id] = course
                        added++
                    }
                    old.userEdited -> keptEdited++
                    else -> {
                        merged[course.id] = course
                        updated++
                    }
                }
            }
            val next = ScheduleValidator.normalize(existing.copy(courses = merged.values.toList()))
            store.write(next)
            ImportResult(
                document = next,
                added = added,
                updated = updated,
                keptEdited = keptEdited,
                retained = existing.courses.size,
                termChanged = existing.meta.term.termName != normalized.meta.term.termName
            )
        }
}
