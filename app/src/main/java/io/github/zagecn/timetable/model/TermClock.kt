package io.github.zagecn.timetable.model

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/** 学期日期换算：只依赖 term.startDate + totalWeeks，不做任何网络校时。 */
object TermClock {

    private val ISO: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    fun parseDate(text: String?): LocalDate? {
        if (text.isNullOrBlank()) return null
        return try {
            LocalDate.parse(text.trim(), ISO)
        } catch (e: DateTimeParseException) {
            null
        }
    }

    fun mondayOf(date: LocalDate): LocalDate =
        date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    /** 今天属于第几周；开学日之前返回 0 或负数，由调用方 clamp。 */
    fun currentWeek(startDate: String?, today: LocalDate = LocalDate.now()): Int {
        val start = parseDate(startDate) ?: return 1
        val days = ChronoUnit.DAYS.between(start, today)
        return Math.floorDiv(days, 7L).toInt() + 1
    }

    fun weekRange(startDate: String?, week: Int): Pair<LocalDate, LocalDate>? {
        val start = parseDate(startDate) ?: return null
        val monday = start.plusWeeks((week - 1).toLong())
        return monday to monday.plusDays(6)
    }
}
