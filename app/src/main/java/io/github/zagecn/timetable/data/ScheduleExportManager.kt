package io.github.zagecn.timetable.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.github.zagecn.timetable.model.ScheduleDocument
import io.github.zagecn.timetable.model.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 导出到"用户共享存储"。
 *
 * 两条路径，都不申请存储权限：
 * 1. Android 10+：MediaStore 直接写 `Download/课表/xxx.json`；
 * 2. 任意版本：SAF `ACTION_CREATE_DOCUMENT`，由用户自己选目录（由 Fragment 发起）。
 *
 * 隐私处理（S-24 / D9，审计 R-06）：
 *   · 默认脱敏：隐去教师、教室、备注、来源 URL 与原始单元格
 *   · 元数据不带页面标题，只留学期信息
 *   · 支持口令加密导出：走 [PortableCrypto]（PBKDF2 + AES-256-GCM），
 *     加密后的文件名后缀为 `.json.enc`，落地即密文，同设备的其他应用读不出内容
 */
class ScheduleExportManager(
    context: Context,
    private val codec: ScheduleJsonCodec = ScheduleJsonCodec()
) {

    private val appContext: Context = context.applicationContext

    data class Options(
        val includeTeacher: Boolean = false,
        val includeLocation: Boolean = false
    )

    /** 明文 JSON（保留给"复制到剪贴板"这类只需要文本的场景） */
    fun buildJson(document: ScheduleDocument, options: Options): String =
        codec.encode(redact(document, options))

    /**
     * 导出内容。`password` 为 null 时是明文 UTF-8 JSON；
     * 非 null 时是 [PortableCrypto] 加密后的字节，只能靠同一口令还原。
     */
    fun buildPayload(
        document: ScheduleDocument,
        options: Options,
        password: CharArray?
    ): ByteArray {
        val plain = buildJson(document, options).toByteArray(Charsets.UTF_8)
        return if (password == null) plain else PortableCrypto.encrypt(plain, password)
    }

    /**
     * 文件名只带学期与时间戳：不含学校名、不含页面标题。
     * 审计 R-06：文件名进"下载"目录后会被文件管理器、云盘索引，所以它本身也不能是情报。
     */
    fun suggestedFileName(document: ScheduleDocument, encrypted: Boolean = false): String {
        val term = document.meta.term.termName.ifBlank { "课表" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.CHINA).format(Date())
        val name = sanitize("课表_${term}_$stamp")
        return if (encrypted) "$name.json.enc" else "$name.json"
    }

    fun mimeType(encrypted: Boolean): String =
        if (encrypted) "application/octet-stream" else "application/json"

    /** SAF 写入（所有版本可用，无需权限）。 */
    suspend fun writeToUri(uri: Uri, payload: ByteArray) = withContext(Dispatchers.IO) {
        val stream = appContext.contentResolver.openOutputStream(uri, "wt")
            ?: throw IOException("无法打开目标文件")
        stream.use { out ->
            out.write(payload)
            out.flush()
        }
    }

    /**
     * Android 10+ 直接写系统下载目录；低于 Q 返回 null，由调用方回退到 SAF。
     */
    suspend fun writeToDownloads(
        payload: ByteArray,
        fileName: String,
        mimeType: String = "application/json"
    ): Uri? = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@withContext null
        val resolver = appContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER_NAME)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return@withContext null
        try {
            val stream = resolver.openOutputStream(uri) ?: throw IOException("无法写入下载目录")
            stream.use { out -> out.write(payload) }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /**
     * 脱敏：teacher / location 按用户勾选保留，其余一律清空。
     * 来源 URL、UA、学校名、原始单元格永远不导出——它们是排错信息，不是课表内容。
     */
    private fun redact(document: ScheduleDocument, options: Options): ScheduleDocument {
        val keepNote = options.includeTeacher && options.includeLocation
        val courses = document.courses.map { course ->
            course.copy(
                teacher = if (options.includeTeacher) course.teacher else null,
                location = if (options.includeLocation) course.location else null,
                note = if (keepNote) course.note else null,
                extra = null,
                sessions = course.sessions.map { session -> redactSession(session, options) }
            )
        }
        return document.copy(
            courses = courses,
            meta = document.meta.copy(
                source = document.meta.source?.copy(
                    entryUrl = null,
                    finalUrl = null,
                    userAgent = null,
                    schoolName = null,
                    extractorVersion = null,
                    parserVersion = null,
                    capturedAt = null
                )
            )
        )
    }

    private fun redactSession(session: Session, options: Options): Session = session.copy(
        teacher = if (options.includeTeacher) session.teacher else null,
        location = if (options.includeLocation) session.location else null
    )

    private fun sanitize(name: String): String = name.replace(Regex("[\\\\/:*?\"<>|\\s]"), "_")

    companion object {
        private const val FOLDER_NAME = "课表"
    }
}
