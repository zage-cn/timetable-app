package io.github.zagecn.timetable.data

import io.github.zagecn.timetable.model.ScheduleDocument

/**
 * 存储抽象：上层只认"读出/写入一个 ScheduleDocument"。
 *
 * 当前实现：[EncryptedFileScheduleStore]（整份文档 AES-GCM 加密后落盘）。
 * 若将来数据量变大需要查询、归档、全文检索，可以新增 Room/SQLCipher 实现，
 * 替换顺序见 docs/存储方案说明.md，Repository 与 UI 无需改动。
 */
interface ScheduleStore {
    suspend fun read(): ScheduleDocument?
    suspend fun write(document: ScheduleDocument)
    suspend fun clear()
}

/** 解密失败 / 文件损坏 / 密钥丢失统一抛这个异常，UI 提示"数据损坏"并提供清空重建。 */
class StoreCorruptedException(message: String, cause: Throwable? = null) : Exception(message, cause)
