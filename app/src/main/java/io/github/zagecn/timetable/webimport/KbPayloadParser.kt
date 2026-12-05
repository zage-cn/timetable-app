package io.github.zagecn.timetable.webimport

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException

/**
 * 【整合对接点 ④】JSON 解析入口：把 [com.local.courseweb.CourseWebView] 抛上来的字符串
 * 变成 Gson 实体。
 *
 * 关于「JSON 字符串的 JSON 编码」：
 * B 模块在这一步已经做过反转义（JsBridge.toJsonObject），送过来的 obj.toString()
 * 是标准 JSON 文本，所以这里直接 gson.fromJson 即可，不需要再 JSONTokener 解一层。
 *
 * 三个结果分支，对应 UI 三种提示：
 *   Success  —— 拿到 payload，进入映射与入库
 *   Empty    —— 脚本跑通了但页面里没课表（NO_TABLE 等），提示用户先进入课表页
 *   Failure  —— 结构不对 / 不是 JSON，属于异常，提示重试
 */
class KbPayloadParser(private val gson: Gson = defaultGson()) {

    sealed class Result {
        data class Success(val payload: KbPayloadDto, val info: KbInfoDto?) : Result()

        /** 页面里没有可识别的课表（不是 bug，是用户还没打开课表页） */
        data class Empty(val code: String, val message: String) : Result()

        /** 数据本身不可用 */
        data class Failure(val code: String, val message: String) : Result()
    }

    fun parse(envelopeJson: String): Result {
        if (envelopeJson.isBlank()) return Result.Failure("EMPTY_JSON", "没有收到页面数据")

        val envelope: KbEnvelopeDto? = try {
            gson.fromJson(envelopeJson, KbEnvelopeDto::class.java)
        } catch (e: JsonParseException) {
            null
        }
        if (envelope == null) {
            return Result.Failure("BAD_JSON", "页面数据格式异常，请重试")
        }

        val info = envelope.kb

        // 脚本自己报的失败（NO_TABLE / NO_DOCUMENT / FRAME_SKIPPED …）
        if (info != null && info.ok == false) {
            val code = info.error?.code ?: "KB_UNKNOWN"
            val message = info.error?.message ?: "没在当前页面找到课表"
            return Result.Empty(code, message)
        }

        val payload = envelope.payload
            ?: return Result.Failure("NO_PAYLOAD", "没有解析出课程数据，请重试")

        val courses = payload.courses
        if (courses.isNullOrEmpty()) {
            return Result.Empty("NO_COURSE", "页面里没有解析到课程，请确认课表已显示完整")
        }
        return Result.Success(payload, info)
    }

    companion object {
        fun defaultGson(): Gson = GsonBuilder()
            // 教务页面可能吐出 1.0 这种数字写成字符串的情况，宽松一点更稳
            .setLenient()
            .create()
    }
}
