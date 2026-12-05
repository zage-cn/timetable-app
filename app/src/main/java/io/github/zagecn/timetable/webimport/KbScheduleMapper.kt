package io.github.zagecn.timetable.webimport

import io.github.zagecn.timetable.model.Course
import io.github.zagecn.timetable.model.ParseWarning
import io.github.zagecn.timetable.model.ScheduleDocument
import io.github.zagecn.timetable.model.ScheduleMeta
import io.github.zagecn.timetable.model.Session
import io.github.zagecn.timetable.model.SourceMeta
import io.github.zagecn.timetable.model.TermClock
import io.github.zagecn.timetable.model.TermMeta
import io.github.zagecn.timetable.model.TimeSlot
import com.google.gson.JsonElement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * 【整合对接点 ⑤】外部 JSON → 领域模型。
 *
 * 原则：
 *   1. 不臆造课程：JS 给了什么就是什么，只做「补空」与「收敛到契约」；
 *   2. 不丢课程：周次识别失败这类情况按总周数兜底 + 写 warning，而不是把课删掉；
 *   3. 补原生侧才有的字段：开学第一周周一（startDate）、学期名、学校信息 —— 这几项
 *      页面里读不到（C 模块 README 第八节列了同样的清单）；
 *   4. id 不在这里生成：交给 [io.github.zagecn.timetable.model.ScheduleValidator.normalize]，
 *      保证与手动录入走同一套业务键哈希（6.4 第 6 条）。
 */
class KbScheduleMapper {

    /**
     * 映射所需的外部上下文。
     *
     * @param baseline 库里已有的课表：用来继承「开学日期」「学期名」这类用户已经设置过的值
     * @param fallbackTerm 兜底学期（来自 ScheduleRepository.defaultMeta()）
     * @param defaultTimeSlots 兜底作息（来自 TimeSlotTemplates）
     */
    data class Context(
        val baseline: ScheduleDocument?,
        val fallbackTerm: TermMeta,
        val defaultTimeSlots: List<TimeSlot>,
        val entryUrl: String?,
        val schoolId: String?,
        val schoolName: String?,
        val capturedAtMillis: Long = System.currentTimeMillis()
    )

    data class Mapped(
        val document: ScheduleDocument,
        val courseCount: Int,
        val droppedCourseCount: Int
    )

    fun map(payload: KbPayloadDto, ctx: Context): Mapped {
        val warnings = ArrayList<ParseWarning>()

        // ---------------- schema 版本 ----------------
        val schemaVersion = payload.schemaVersion ?: 1
        if (schemaVersion > 1) {
            warnings += ParseWarning(
                "SCHEMA_TOO_NEW",
                "页面脚本产出的结构版本为 $schemaVersion，高于当前支持的 1，字段可能识别不全"
            )
        }

        // ---------------- 学期：JS 缺的字段由原生补 ----------------
        val dtoTerm = payload.meta?.term
        val baseTerm = ctx.baseline?.meta?.term
        val termName = dtoTerm?.termName?.trim().orEmpty().ifBlank {
            baseTerm?.termName ?: ctx.fallbackTerm.termName
        }
        val sameTermAsBaseline = baseTerm != null && baseTerm.termName == termName

        // JS 读不到 startDate（页面里没有校历），这里按「页面 > 同 term 的本地设置 > 兜底」取值
        val dtoStart = dtoTerm?.startDate?.takeIf { TermClock.parseDate(it) != null }
        val baseStart = baseTerm?.startDate?.takeIf { TermClock.parseDate(it) != null }
        val startDate = dtoStart
            ?: (if (sameTermAsBaseline) baseStart else null)
            ?: ctx.fallbackTerm.startDate
        if (dtoStart == null) {
            warnings += ParseWarning(
                "START_DATE_FILLED",
                "页面未提供开学日期，已使用本地设置（$startDate）。如与学校校历不符，请在「学期设置」里改一次"
            )
        }

        val dtoWeeks = dtoTerm?.totalWeeks
        val baseWeeks = if (sameTermAsBaseline) baseTerm?.totalWeeks else null
        val totalWeeks = (dtoWeeks ?: baseWeeks ?: ctx.fallbackTerm.totalWeeks).coerceIn(1, 30)

        val term = TermMeta(
            academicYear = dtoTerm?.academicYear ?: baseTerm?.academicYear ?: ctx.fallbackTerm.academicYear,
            termNo = dtoTerm?.termNo ?: baseTerm?.termNo ?: ctx.fallbackTerm.termNo,
            termName = termName,
            startDate = startDate,
            totalWeeks = totalWeeks,
            timezone = dtoTerm?.timezone ?: ctx.fallbackTerm.timezone
        )

        // ---------------- 课程 ----------------
        val courses = ArrayList<Course>()
        var dropped = 0
        for (dto in payload.courses.orEmpty()) {
            val name = dto.name?.trim().orEmpty()
            if (name.isEmpty()) {
                dropped++
                warnings += ParseWarning("EMPTY_NAME", "有一条课程没有识别出名称，已跳过")
                continue
            }

            val sessions = ArrayList<Session>()
            for (s in dto.sessions.orEmpty()) {
                val day = s.dayOfWeek ?: continue
                if (day !in 1..7) {
                    warnings += ParseWarning("BAD_DAY", "《$name》有一条上课时间的星期不在 1..7，已跳过", dto.id)
                    continue
                }
                val rawStart = s.startSlot ?: continue
                val rawEnd = s.endSlot ?: rawStart
                // 只做硬上限保护，具体合法性由 ScheduleValidator 统一判定
                val startSlot = rawStart.coerceIn(1, SLOT_HARD_LIMIT)
                val endSlot = rawEnd.coerceIn(startSlot, SLOT_HARD_LIMIT)

                val declaredWeeks = s.weeks.orEmpty().filter { it in 1..totalWeeks }.distinct().sorted()
                val weeks = if (declaredWeeks.isEmpty()) {
                    warnings += ParseWarning(
                        "WEEKS_FALLBACK",
                        "《$name》第${day}天第${startSlot}节没有识别出周次，已按第 1-$totalWeeks 周处理，请核对",
                        dto.id
                    )
                    (1..totalWeeks).toList()
                } else {
                    declaredWeeks
                }

                sessions += Session(
                    sessionId = s.sessionId.orEmpty(),
                    dayOfWeek = day,
                    startSlot = startSlot,
                    endSlot = endSlot,
                    weeks = weeks,
                    weekParity = s.weekParity?.takeIf { it in PARITIES } ?: "all",
                    startTime = s.startTime,
                    endTime = s.endTime,
                    teacher = s.teacher,
                    location = s.location,
                    isMakeup = s.isMakeup ?: false,
                    rawWeekText = s.rawWeekText
                )
            }

            if (sessions.isEmpty()) {
                dropped++
                warnings += ParseWarning("NO_SESSION", "《$name》没有解析出有效的上课时间，已跳过", dto.id)
                continue
            }

            courses += Course(
                id = dto.id.orEmpty(),
                name = name,
                teacher = dto.teacher?.trim()?.takeIf { it.isNotEmpty() },
                location = dto.location?.trim()?.takeIf { it.isNotEmpty() },
                campus = dto.campus?.trim()?.takeIf { it.isNotEmpty() },
                credit = dto.credit,
                courseType = dto.courseType?.trim()?.takeIf { it.isNotEmpty() },
                classGroup = dto.classGroup?.trim()?.takeIf { it.isNotEmpty() },
                color = dto.color?.takeIf { it.startsWith("#") },
                note = dto.note,
                userEdited = false,
                sessions = sessions,
                extra = toJsonObject(dto.extra)
            )
        }

        // ---------------- 作息：缺哪节补哪节，保证 startSlot/endSlot 都能在表里找到 ----------------
        var maxSlot = 0
        for (course in courses) {
            for (session in course.sessions) {
                maxSlot = maxOf(maxSlot, session.startSlot, session.endSlot)
            }
        }
        val timeSlots = fillSlots(
            payload.timeSlots.orEmpty().mapNotNull { it.toTimeSlot() },
            maxSlot,
            ctx.defaultTimeSlots
        )

        // ---------------- 来源元数据 ----------------
        val dtoSource = payload.meta?.source
        val source = SourceMeta(
            schoolId = dtoSource?.schoolId ?: ctx.schoolId,
            schoolName = dtoSource?.schoolName ?: ctx.schoolName,
            systemType = dtoSource?.systemType?.takeIf { it.isNotBlank() } ?: "custom",
            entryUrl = dtoSource?.entryUrl ?: ctx.entryUrl,
            finalUrl = dtoSource?.finalUrl,
            userAgent = dtoSource?.userAgent,
            capturedAt = dtoSource?.capturedAt ?: isoTime(ctx.capturedAtMillis),
            extractorVersion = dtoSource?.extractorVersion,
            parserVersion = dtoSource?.parserVersion
        )

        payload.meta?.warnings.orEmpty().forEach { w ->
            val code = w.code.orEmpty()
            if (code.isBlank()) return@forEach
            warnings += ParseWarning(code, w.message?.takeIf { it.isNotBlank() } ?: code, w.courseId)
        }

        val meta = ScheduleMeta(
            source = source,
            term = term,
            confidence = (payload.meta?.confidence ?: 1.0).coerceIn(0.0, 1.0),
            strategy = payload.meta?.strategy?.takeIf { it.isNotBlank() } ?: "js_extractor",
            warnings = warnings
        )

        return Mapped(
            document = ScheduleDocument(
                meta = meta,
                timeSlots = timeSlots,
                courses = courses
            ),
            courseCount = courses.size,
            droppedCourseCount = dropped
        )
    }

    // ------------------------------------------------------------------ 工具

    private fun KbTimeSlotDto.toTimeSlot(): TimeSlot? {
        val idx = index ?: return null
        val startText = start?.takeIf { TIME.matches(it) } ?: return null
        val endText = end?.takeIf { TIME.matches(it) } ?: return null
        if (idx < 1 || startText >= endText) return null
        return TimeSlot(
            index = idx,
            name = name?.takeIf { it.isNotBlank() } ?: "第${idx}节",
            start = startText,
            end = endText,
            period = period
        )
    }

    /**
     * 补齐节次表：契约要求 index 从 1 连续递增，且 session 的节次必须落在表内（6.4 第 2 条）。
     * 正常情况下 JS 已经给了完整 12 节，这里只在缺节时才动手。
     */
    private fun fillSlots(raw: List<TimeSlot>, maxSlot: Int, template: List<TimeSlot>): List<TimeSlot> {
        // 保留脚本给出的整张作息表（哪怕后面的节次这节课没用到），只把缺口补上
        val target = maxOf(maxSlot, raw.maxOfOrNull { it.index } ?: 0)
        if (target <= 0) return raw.sortedBy { it.index }
        val byIndex = raw.filter { it.index in 1..target }.associateBy { it.index }.toMutableMap()
        for (i in 1..target) {
            if (byIndex[i] == null) {
                byIndex[i] = template.firstOrNull { it.index == i }
                    ?: TimeSlot(index = i, name = "第${i}节", start = "08:00", end = "08:45")
            }
        }
        return (1..target).map { byIndex.getValue(it) }
    }

    /** Gson 的 JsonElement → kotlinx 的 JsonObject（D 模块 extra 字段的类型） */
    private fun toJsonObject(element: JsonElement?): JsonObject? {
        if (element == null) return null
        val text = element.toString()
        if (text.isBlank() || text == "null") return null
        return runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
    }

    /** 脚本没给 capturedAt 时的兜底：按本机时区写 ISO-8601（6.3 要求该字段必填） */
    private fun isoTime(millis: Long): String = runCatching {
        java.time.Instant.ofEpochMilli(millis)
            .atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    }.getOrDefault("")

    private companion object {
        val TIME = Regex("^\\d{2}:\\d{2}$")
        val PARITIES = setOf("all", "odd", "even")

        /** 节次硬上限：防止页面给出 999 这种脏数据撑爆 UI */
        const val SLOT_HARD_LIMIT = 20
    }
}
