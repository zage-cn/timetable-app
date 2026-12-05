package io.github.zagecn.timetable.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/**
 * UI 偏好（不是课表本身）：隐私同意状态、上次查看的周次、单双周模式、导出偏好。
 *
 * 同样加密。虽然不含学号密码，但"上周看到第几周""导出过几次"也属于可被画像的行为数据，
 * 与课表用同一把 Keystore 密钥、不同 AAD，避免两文件密文互相替换。
 */
@Serializable
data class UiSettings(
    val privacyAccepted: Boolean = false,
    val parityMode: String = "ALL",
    val lastViewedWeek: Int = 0,
    val lastExportIncludeTeacher: Boolean = false,
    val lastExportIncludeLocation: Boolean = false,
    /** 上次是否勾选了「用口令加密导出」（R-06）。只记偏好，绝不记口令本身 */
    val lastExportEncrypted: Boolean = false
)

class SettingsStore(
    context: Context,
    private val crypto: CryptoBox = CryptoBox()
) {

    private val file = File(context.applicationContext.filesDir, FILE_NAME)
    private val tmpFile = File(context.applicationContext.filesDir, "$FILE_NAME.tmp")
    private val mutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun read(): UiSettings = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!file.exists()) return@withLock UiSettings()
            runCatching {
                val plain = crypto.decrypt(file.readBytes(), AAD)
                json.decodeFromString(UiSettings.serializer(), String(plain, Charsets.UTF_8))
            }.getOrDefault(UiSettings())
        }
    }

    suspend fun write(settings: UiSettings) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val plain = json.encodeToString(UiSettings.serializer(), settings).toByteArray(Charsets.UTF_8)
            val envelope = crypto.encrypt(plain, AAD)
            FileOutputStream(tmpFile).use { out ->
                out.write(envelope)
                out.flush()
                out.fd.sync()
            }
            if (!tmpFile.renameTo(file)) {
                file.delete()
                if (!tmpFile.renameTo(file)) tmpFile.delete()
            }
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (tmpFile.exists()) tmpFile.delete()
            if (file.exists()) file.delete()
        }
    }

    companion object {
        private const val FILE_NAME = "ui-settings.enc"
        private const val AAD = "timetable/ui-settings/v1"
    }
}
