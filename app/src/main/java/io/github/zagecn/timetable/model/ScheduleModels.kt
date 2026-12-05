package io.github.zagecn.timetable.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * 全局统一的课程 JSON 契约（严格对齐《产品设计方案》第 6.2 节）。
 *
 * 数据流：WebView 模块产出的 JSON 字符串 / 导入文件 / 数据库 / UI 渲染 / 导出文件
 * 全部使用这一套结构，不在任何边界上私自定义中间格式。
 */
const val SCHEMA_VERSION: Int = 1

/** 一份完整的课表文档（= 一个学期）。 */
@Serializable
data class ScheduleDocument(
    val schemaVersion: Int = SCHEMA_VERSION,
    val meta: ScheduleMeta,
    val timeSlots: List<TimeSlot> = emptyList(),
    val courses: List<Course> = emptyList()
)

@Serializable
data class ScheduleMeta(
    val source: SourceMeta? = null,
    val term: TermMeta,
    val confidence: Double = 1.0,
    val strategy: String = "manual",
    val warnings: List<ParseWarning> = emptyList()
)

/** 来源元数据：哪一次导入、从哪个页面、用什么解析器版本得到的数据。 */
@Serializable
data class SourceMeta(
    val schoolId: String? = null,
    val schoolName: String? = null,
    val systemType: String = "custom",
    val entryUrl: String? = null,
    val finalUrl: String? = null,
    val userAgent: String? = null,
    val capturedAt: String? = null,
    val extractorVersion: String? = null,
    val parserVersion: String? = null
)

/** 学期信息：开学第一周周一 + 总周数，是"当前第几周"的唯一计算依据。 */
@Serializable
data class TermMeta(
    val academicYear: String? = null,
    val termNo: Int? = null,
    val termName: String,
    /** yyyy-MM-dd，必须是第 1 周的周一 */
    val startDate: String,
    val totalWeeks: Int = 20,
    val timezone: String = "Asia/Shanghai"
)

@Serializable
data class ParseWarning(
    val code: String,
    val message: String,
    val courseId: String? = null
)

/** 作息配置：节次时间表。index 从 1 连续递增。 */
@Serializable
data class TimeSlot(
    val index: Int,
    val name: String,
    val start: String,
    val end: String,
    val period: String? = null
)

@Serializable
data class Course(
    val id: String,
    val name: String,
    val teacher: String? = null,
    val location: String? = null,
    val campus: String? = null,
    val credit: Double? = null,
    val courseType: String? = null,
    val classGroup: String? = null,
    /** #RRGGBB；为空时 UI 按 id 哈希取色 */
    val color: String? = null,
    val note: String? = null,
    /** 用户手动改过则 true，重新导入时默认不覆盖（决策 D3） */
    val userEdited: Boolean = false,
    val sessions: List<Session> = emptyList(),
    /** 原始单元格与未知字段，永不参与业务判断 */
    val extra: JsonObject? = null
)

/** 一次上课安排：星期 + 节次区间 + 显式周次数组。 */
@Serializable
data class Session(
    val sessionId: String,
    /** 1=周一 … 7=周日 */
    val dayOfWeek: Int,
    val startSlot: Int,
    val endSlot: Int,
    /** 升序去重，范围 1..totalWeeks */
    val weeks: List<Int> = emptyList(),
    /** all / odd / even，仅作展示提示，权威以 weeks 为准 */
    val weekParity: String = "all",
    val startTime: String? = null,
    val endTime: String? = null,
    val teacher: String? = null,
    val location: String? = null,
    val isMakeup: Boolean = false,
    val rawWeekText: String? = null
)
