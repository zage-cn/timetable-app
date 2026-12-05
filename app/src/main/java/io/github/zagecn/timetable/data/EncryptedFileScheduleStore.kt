package io.github.zagecn.timetable.data

import android.content.Context
import io.github.zagecn.timetable.model.ScheduleDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException

/**
 * 加密文件存储：一份学期文档 = 一个 `.enc` 文件。
 *
 * 为什么不是明文的 SharedPreferences / 明文 SQLite：
 * 手机被 root、被取证工具整盘拷走时，SharedPreferences 与 SQLite 都是可直接读的文本。
 * 这里落盘的每个字节都是 AES-GCM 密文，密钥在 Keystore 里，拷走文件也解不开。
 *
 * 写入协议（防止断电/崩溃留下半截数据）：
 *   1. 序列化 -> 2. 加密 -> 3. 写 `.tmp` -> 4. fd.sync() -> 5. rename 覆盖正式文件
 */
class EncryptedFileScheduleStore(
    context: Context,
    private val crypto: CryptoBox = CryptoBox(),
    private val codec: ScheduleJsonCodec = ScheduleJsonCodec()
) : ScheduleStore {

    private val dir: File = File(context.applicationContext.filesDir, "schedule")
    private val file: File = File(dir, FILE_NAME)
    private val tmpFile: File = File(dir, "$FILE_NAME.tmp")
    private val mutex = Mutex()

    override suspend fun read(): ScheduleDocument? = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!file.exists()) return@withLock null
            val envelope = try {
                file.readBytes()
            } catch (e: IOException) {
                throw StoreCorruptedException("读取本地课表失败", e)
            }
            val plain = try {
                crypto.decrypt(envelope, AAD)
            } catch (e: GeneralSecurityException) {
                throw StoreCorruptedException("本地课表解密失败，数据可能已损坏或密钥已失效", e)
            } catch (e: IllegalArgumentException) {
                throw StoreCorruptedException("本地课表文件格式异常", e)
            }
            try {
                codec.decode(String(plain, Charsets.UTF_8))
            } catch (e: Exception) {
                throw StoreCorruptedException("本地课表内容无法解析", e)
            }
        }
    }

    override suspend fun write(document: ScheduleDocument) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建本地数据目录")
            val plain = codec.encode(document).toByteArray(Charsets.UTF_8)
            val envelope = crypto.encrypt(plain, AAD)
            FileOutputStream(tmpFile).use { out ->
                out.write(envelope)
                out.flush()
                out.fd.sync()
            }
            if (!tmpFile.renameTo(file)) {
                // rename 在个别机型上跨状态失败：退化为"删旧 + 改名"
                if (file.exists() && !file.delete()) throw IOException("无法覆盖已有课表文件")
                if (!tmpFile.renameTo(file)) throw IOException("课表写入失败")
            }
        }
    }

    override suspend fun clear() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (tmpFile.exists()) tmpFile.delete()
            if (file.exists() && !file.delete()) throw IOException("删除课表文件失败")
        }
    }

    companion object {
        private const val FILE_NAME = "schedule.json.enc"

        /**
         * AAD 绑定文件用途与版本：
         * 把 schedule 的密文改名成 ui-settings.enc 会解密失败，防止密文被替换/重放。
         */
        private const val AAD = "timetable/schedule/v1"
    }
}
