package io.github.zagecn.timetable.model

/**
 * 周次文本 <-> 显式周次数组。
 *
 * 设计约束（6.2 第 2 条）：下游只认 `weeks: IntArray`，
 * "1-16周(单)" 这类原文只在 rawWeekText 里保留，不做二次解析。
 */
object WeekTextParser {

    data class Parsed(
        val weeks: List<Int>,
        /** all / odd / even */
        val parity: String,
        val raw: String
    )

    /**
     * 支持：1-16 / 1-16周 / 第1-16周 / 1,3,5 / 1-8,10-16 / 1-15单 / 2-16双 周
     * 解析失败返回 null，由调用方提示用户改用显式写法。
     */
    fun parse(text: String?, totalWeeks: Int = 30): Parsed? {
        if (text.isNullOrBlank()) return null
        val raw = text.trim()
        val parity = when {
            raw.contains("单") -> "odd"
            raw.contains("双") -> "even"
            else -> "all"
        }
        // 只保留数字与分隔符，去掉“周、第、(、)、单、双”等字样
        var normalized = raw.replace(Regex("[^0-9,\\-，、~～－—]"), " ")
        normalized = normalized.replace(Regex("[，、~～－—]"), ",")

        val weeks = LinkedHashSet<Int>()
        for (part in normalized.split(",")) {
            val piece = part.trim()
            if (piece.isEmpty()) continue
            if (piece.contains("-")) {
                val segment = piece.split("-")
                val from = segment.getOrNull(0)?.trim()?.toIntOrNull() ?: continue
                val to = segment.getOrNull(1)?.trim()?.toIntOrNull() ?: from
                for (w in minOf(from, to)..maxOf(from, to)) {
                    if (w in 1..totalWeeks) weeks += w
                }
            } else {
                piece.toIntOrNull()?.let { if (it in 1..totalWeeks) weeks += it }
            }
        }
        if (weeks.isEmpty()) return null

        val all = weeks.sorted()
        val filtered = when (parity) {
            "odd" -> all.filter { it % 2 == 1 }
            "even" -> all.filter { it % 2 == 0 }
            else -> all
        }.ifEmpty { all }

        return Parsed(filtered, parity, raw)
    }

    /** 反向格式化：把周次数组压成 1-8,10-16 这种紧凑写法。 */
    fun format(weeks: List<Int>, parity: String = "all"): String {
        if (weeks.isEmpty()) return ""
        val sorted = weeks.distinct().sorted()

        // 单/双周且严格隔一个数：压成 "1-15(单)"，与页面原文写法一致
        if (parity != "all" && sorted.size >= 2 && sorted.zipWithNext().all { (a, b) -> b - a == 2 }) {
            val suffix = if (parity == "odd") "单" else "双"
            return "${sorted.first()}-${sorted.last()}($suffix)"
        }

        val builder = StringBuilder()
        var rangeStart = sorted.first()
        var previous = sorted.first()
        for (i in 1..sorted.size) {
            val current = sorted.getOrNull(i)
            if (current != null && current == previous + 1) {
                previous = current
                continue
            }
            if (builder.isNotEmpty()) builder.append(',')
            if (rangeStart == previous) builder.append(rangeStart) else builder.append("$rangeStart-$previous")
            if (current != null) {
                rangeStart = current
                previous = current
            }
        }
        return when (parity) {
            "odd" -> "$builder(单)"
            "even" -> "$builder(双)"
            else -> builder.toString()
        }
    }
}
