package io.github.zagecn.timetable.webimport

import com.google.gson.JsonElement
import com.google.gson.annotations.SerializedName

/**
 * 课程 JSON 的 **Gson 边界实体**（严格对齐产品方案 6.2，字段名与 JSON 一一对应）。
 *
 * ---------------------------------------------------------------------------
 * 为什么这里还有一套 DTO，而不是直接用 model 包里的 [io.github.zagecn.timetable.model.ScheduleDocument]？
 *
 * D 模块的实体是 kotlinx.serialization 模型（@Serializable），好处是存储/导入导出共用一套；
 * 但它的 `extra: JsonObject` 是 kotlinx 的类型，且 `term.startDate`、`term.termName` 都是非空，
 * 而 JS 抓来的数据这两个字段天然缺省（页面里读不到开学日期）。
 * 直接用 Gson 反序列化到 kotlinx 模型会出现两类问题：
 *   1) Gson 用 Unsafe 造对象，Kotlin 的默认值不生效 → 非空字段真的会是 null，后续 NPE；
 *   2) extra 的类型对不上。
 *
 * 所以这里用 DTO 承接「不保证完整」的外部数据：**全部字段可空**，缺省即 null，
 * 由 [KbScheduleMapper] 补齐并转成领域模型。课程结构本身一个字段都没改，
 * 只是把「外部输入」与「内部契约」隔开。
 * ---------------------------------------------------------------------------
 */

/** 容器回传的最外层：B 的契约字段 + 我们塞进去的 payload */
data class KbEnvelopeDto(
    @SerializedName("extractorVersion") val extractorVersion: String? = null,
    @SerializedName("title") val title: String? = null,
    @SerializedName("roleHint") val roleHint: String? = null,
    @SerializedName("truncated") val truncated: Boolean? = null,
    @SerializedName("kb") val kb: KbInfoDto? = null,
    @SerializedName("payload") val payload: KbPayloadDto? = null
)

/** 适配层附带的提取信息（排错用，不参与业务判断） */
data class KbInfoDto(
    @SerializedName("ok") val ok: Boolean? = null,
    @SerializedName("schemaVersion") val schemaVersion: Int? = null,
    @SerializedName("adapterVersion") val adapterVersion: String? = null,
    @SerializedName("elapsedMs") val elapsedMs: Long? = null,
    @SerializedName("waitMs") val waitMs: Long? = null,
    @SerializedName("tableSelector") val tableSelector: String? = null,
    @SerializedName("error") val error: KbErrorDto? = null
)

data class KbErrorDto(
    @SerializedName("code") val code: String? = null,
    @SerializedName("message") val message: String? = null
)

/** 6.2 的顶层文档 */
data class KbPayloadDto(
    @SerializedName("schemaVersion") val schemaVersion: Int? = null,
    @SerializedName("meta") val meta: KbMetaDto? = null,
    @SerializedName("timeSlots") val timeSlots: List<KbTimeSlotDto>? = null,
    @SerializedName("courses") val courses: List<KbCourseDto>? = null
)

data class KbMetaDto(
    @SerializedName("source") val source: KbSourceDto? = null,
    @SerializedName("term") val term: KbTermDto? = null,
    @SerializedName("confidence") val confidence: Double? = null,
    @SerializedName("strategy") val strategy: String? = null,
    @SerializedName("warnings") val warnings: List<KbWarningDto>? = null
)

data class KbSourceDto(
    @SerializedName("schoolId") val schoolId: String? = null,
    @SerializedName("schoolName") val schoolName: String? = null,
    @SerializedName("systemType") val systemType: String? = null,
    @SerializedName("entryUrl") val entryUrl: String? = null,
    @SerializedName("finalUrl") val finalUrl: String? = null,
    @SerializedName("userAgent") val userAgent: String? = null,
    @SerializedName("capturedAt") val capturedAt: String? = null,
    @SerializedName("extractorVersion") val extractorVersion: String? = null,
    @SerializedName("parserVersion") val parserVersion: String? = null
)

data class KbTermDto(
    @SerializedName("academicYear") val academicYear: String? = null,
    @SerializedName("termNo") val termNo: Int? = null,
    @SerializedName("termName") val termName: String? = null,
    /** 页面通常读不到，为 null 时由原生补 */
    @SerializedName("startDate") val startDate: String? = null,
    @SerializedName("totalWeeks") val totalWeeks: Int? = null,
    @SerializedName("timezone") val timezone: String? = null
)

data class KbWarningDto(
    @SerializedName("code") val code: String? = null,
    @SerializedName("message") val message: String? = null,
    @SerializedName("courseId") val courseId: String? = null
)

data class KbTimeSlotDto(
    @SerializedName("index") val index: Int? = null,
    @SerializedName("name") val name: String? = null,
    @SerializedName("start") val start: String? = null,
    @SerializedName("end") val end: String? = null,
    @SerializedName("period") val period: String? = null
)

data class KbCourseDto(
    @SerializedName("id") val id: String? = null,
    @SerializedName("name") val name: String? = null,
    @SerializedName("teacher") val teacher: String? = null,
    @SerializedName("location") val location: String? = null,
    @SerializedName("campus") val campus: String? = null,
    @SerializedName("credit") val credit: Double? = null,
    @SerializedName("courseType") val courseType: String? = null,
    @SerializedName("classGroup") val classGroup: String? = null,
    @SerializedName("color") val color: String? = null,
    @SerializedName("note") val note: String? = null,
    @SerializedName("userEdited") val userEdited: Boolean? = null,
    @SerializedName("sessions") val sessions: List<KbSessionDto>? = null,
    /** 原始单元格文本等未知字段，原样保留（6.1 第 3 条「未知不丢」） */
    @SerializedName("extra") val extra: JsonElement? = null
)

data class KbSessionDto(
    @SerializedName("sessionId") val sessionId: String? = null,
    @SerializedName("dayOfWeek") val dayOfWeek: Int? = null,
    @SerializedName("startSlot") val startSlot: Int? = null,
    @SerializedName("endSlot") val endSlot: Int? = null,
    @SerializedName("weeks") val weeks: List<Int>? = null,
    @SerializedName("weekParity") val weekParity: String? = null,
    @SerializedName("startTime") val startTime: String? = null,
    @SerializedName("endTime") val endTime: String? = null,
    @SerializedName("teacher") val teacher: String? = null,
    @SerializedName("location") val location: String? = null,
    @SerializedName("isMakeup") val isMakeup: Boolean? = null,
    @SerializedName("rawWeekText") val rawWeekText: String? = null
)
