package io.github.zagecn.timetable.data

import io.github.zagecn.timetable.model.ScheduleDocument
import kotlinx.serialization.json.Json

/**
 * 唯一的 JSON 编解码入口：库内存储、导入、导出全部走这里，保证格式一致。
 *
 * ignoreUnknownKeys = true：契约允许"只增字段"，旧版本遇到新字段不崩。
 * 空值统一写 null（kotlinx 默认 explicitNulls = true），不出现 "" / 0 之类的伪空值。
 */
class ScheduleJsonCodec {

    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun encode(document: ScheduleDocument): String =
        json.encodeToString(ScheduleDocument.serializer(), document)

    fun decode(text: String): ScheduleDocument =
        json.decodeFromString(ScheduleDocument.serializer(), text)
}
