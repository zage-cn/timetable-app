package io.github.zagecn.timetable.data

import android.content.Context
import android.net.Uri
import io.github.zagecn.timetable.model.SCHEMA_VERSION
import io.github.zagecn.timetable.model.ScheduleDocument
import io.github.zagecn.timetable.model.ScheduleValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 从用户选择的本地 JSON 文件导入。
 *
 * 全流程离线：SAF 拿到 uri -> 读字节 -> 解析 -> 校验 -> 交给 Repository 合并。
 * 不匹配 schemaVersion 时整单拒绝，不做"部分导入"（6.5）。
 */
class ScheduleImportManager(
    context: Context,
    private val codec: ScheduleJsonCodec = ScheduleJsonCodec()
) {

    private val appContext: Context = context.applicationContext

    sealed interface Result {
        data class Success(val document: ScheduleDocument) : Result
        data class Failure(val message: String) : Result
    }

    suspend fun readText(uri: Uri): String = withContext(Dispatchers.IO) {
        val resolver = appContext.contentResolver
        val input = resolver.openInputStream(uri) ?: throw IOException("无法读取所选文件")
        input.use { stream ->
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val read = stream.read(chunk)
                if (read <= 0) break
                total += read
                if (total > MAX_BYTES) throw IOException("文件超过 ${MAX_BYTES / 1024} KB，已停止读取")
                buffer.write(chunk, 0, read)
            }
            String(buffer.toByteArray(), Charsets.UTF_8)
        }
    }

    fun parse(text: String): Result {
        return try {
            val document = codec.decode(text.trim().removePrefix("\uFEFF"))
            when {
                document.schemaVersion > SCHEMA_VERSION -> Result.Failure(
                    "文件版本（v${document.schemaVersion}）高于当前应用支持的版本（v$SCHEMA_VERSION），请先升级应用。"
                )
                document.courses.isEmpty() -> Result.Failure("文件里没有课程数据。")
                document.meta.term.startDate.isBlank() -> Result.Failure("文件缺少开学日期（meta.term.startDate）。")
                else -> {
                    val normalized = ScheduleValidator.normalize(document)
                    val report = ScheduleValidator.validate(normalized)
                    if (report.blocking.isNotEmpty()) {
                        Result.Failure("课表数据不合法：" + report.blocking.first().message)
                    } else {
                        Result.Success(normalized)
                    }
                }
            }
        } catch (e: SerializationException) {
            Result.Failure("不是合法的课表 JSON：${e.message ?: "解析失败"}")
        } catch (e: IllegalArgumentException) {
            Result.Failure("课表内容不合法：${e.message ?: "未知错误"}")
        } catch (e: Exception) {
            Result.Failure("读取课表失败：${e.message ?: "未知错误"}")
        }
    }

    companion object {
        private const val MAX_BYTES = 2 * 1024 * 1024
    }
}
