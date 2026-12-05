package io.github.zagecn.timetable.model

import java.security.MessageDigest

/**
 * 稳定 ID 生成（对应 6.4 第 6、7 条）。
 *
 * 目的：同一份课表重复导入两次，课程数量与 id 完全一致（幂等），
 * 这样"合并 + 保留用户编辑"才有稳定的对齐依据。
 */
object CourseIdFactory {

    fun courseId(termName: String, name: String, teacher: String?, sessions: List<Session>): String {
        // 多时段课程用「星期最靠前、节次最靠前」的那个时段做锚点
        val anchor = sessions.minWithOrNull(compareBy({ it.dayOfWeek }, { it.startSlot }))
        val key = buildString {
            append(termName).append('|')
            append(name).append('|')
            append(teacher ?: "").append('|')
            if (anchor != null) {
                append(anchor.dayOfWeek).append('|')
                append(anchor.startSlot).append('|')
                append(anchor.weeks.joinToString(","))
            }
        }
        return "c_" + shortHash(key)
    }

    fun sessionId(courseId: String, dayOfWeek: Int, startSlot: Int): String =
        "s_" + shortHash("$courseId|$dayOfWeek|$startSlot")

    private fun shortHash(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
    }
}
