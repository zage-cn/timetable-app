package io.github.zagecn.timetable.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class WeekTextParserTest {

    @Test
    fun `range text becomes explicit weeks`() {
        val parsed = WeekTextParser.parse("1-16周", 20)
        assertNotNull(parsed)
        assertEquals((1..16).toList(), parsed!!.weeks)
        assertEquals("all", parsed.parity)
    }

    @Test
    fun `odd marker keeps only odd weeks`() {
        val parsed = WeekTextParser.parse("1-16周(单)", 20)!!
        assertEquals(listOf(1, 3, 5, 7, 9, 11, 13, 15), parsed.weeks)
        assertEquals("odd", parsed.parity)
    }

    @Test
    fun `comma separated segments are merged`() {
        val parsed = WeekTextParser.parse("1-8,10-12", 20)!!
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8, 10, 11, 12), parsed.weeks)
    }

    @Test
    fun `weeks beyond total are dropped`() {
        val parsed = WeekTextParser.parse("1-30", 18)!!
        assertEquals(18, parsed.weeks.size)
        assertEquals(18, parsed.weeks.last())
    }

    @Test
    fun `garbage text returns null`() {
        assertNull(WeekTextParser.parse("待定", 20))
        assertNull(WeekTextParser.parse("", 20))
    }

    @Test
    fun `format compresses ranges`() {
        assertEquals("1-3", WeekTextParser.format(listOf(1, 2, 3)))
        assertEquals("1-8,10", WeekTextParser.format(listOf(1, 2, 3, 4, 5, 6, 7, 8, 10)))
        assertEquals("1-7(单)", WeekTextParser.format(listOf(1, 3, 5, 7), "odd"))
        assertEquals("2-8(双)", WeekTextParser.format(listOf(2, 4, 6, 8), "even"))
    }

    @Test
    fun `format then parse round trips odd weeks`() {
        val text = WeekTextParser.format(listOf(1, 3, 5, 7), "odd")
        val parsed = WeekTextParser.parse(text, 20)!!
        assertEquals(listOf(1, 3, 5, 7), parsed.weeks)
        assertEquals("odd", parsed.parity)
    }
}

class ScheduleValidatorTest {

    private fun doc(vararg courses: Course) = ScheduleDocument(
        meta = ScheduleMeta(
            term = TermMeta(
                termName = "2026-2027学年第一学期",
                startDate = "2026-09-01",
                totalWeeks = 20
            )
        ),
        timeSlots = TimeSlotTemplates.standard12(),
        courses = courses.toList()
    )

    private fun course(
        name: String = "高等数学A",
        day: Int = 1,
        start: Int = 1,
        end: Int = 2,
        weeks: List<Int> = (1..16).toList(),
        userEdited: Boolean = false
    ) = Course(
        id = "",
        name = name,
        teacher = "张三",
        location = "综合楼A203",
        userEdited = userEdited,
        sessions = listOf(
            Session(
                sessionId = "",
                dayOfWeek = day,
                startSlot = start,
                endSlot = end,
                weeks = weeks
            )
        )
    )

    @Test
    fun `normalize fills ids and times`() {
        val normalized = ScheduleValidator.normalize(doc(course()))
        val course = normalized.courses.single()
        assertTrue(course.id.startsWith("c_"))
        assertTrue(course.sessions.single().sessionId.startsWith("s_"))
        assertEquals("08:00", course.sessions.single().startTime)
        assertEquals("09:40", course.sessions.single().endTime)
        assertTrue(ScheduleValidator.validate(normalized).isValid)
    }

    @Test
    fun `id is stable across repeated imports`() {
        val first = ScheduleValidator.normalize(doc(course())).courses.single().id
        val second = ScheduleValidator.normalize(doc(course())).courses.single().id
        assertEquals(first, second)
    }

    @Test
    fun `unsorted weeks are flagged`() {
        val broken = doc(course(weeks = listOf(3, 1, 2)))
        val report = ScheduleValidator.validate(broken)
        assertTrue(report.violations.any { it.code == "BAD_WEEKS" })
    }

    @Test
    fun `overlapping different courses are reported as conflict`() {
        val document = ScheduleValidator.normalize(
            doc(
                course(name = "高等数学A", day = 2, start = 1, end = 2),
                course(name = "大学英语", day = 2, start = 2, end = 3)
            )
        )
        val conflicts = ScheduleValidator.findConflicts(document, week = 3)
        assertEquals(1, conflicts.size)
        assertEquals(2, conflicts.single().dayOfWeek)
    }

    @Test
    fun `same course overlapping itself is not a conflict`() {
        val document = ScheduleValidator.normalize(doc(course(day = 1, start = 1, end = 2)))
        assertTrue(ScheduleValidator.findConflicts(document, week = 1).isEmpty())
    }

    @Test
    fun `sessions with dangling weeks are dropped`() {
        val document = doc(course(weeks = listOf(99)))
        val normalized = ScheduleValidator.normalize(document)
        assertTrue(normalized.courses.isEmpty())
        assertTrue(normalized.meta.warnings.any { it.code == "SESSION_WEEKS_EMPTY" })
    }
}

class WeekFilterTest {

    private val document = ScheduleValidator.normalize(
        ScheduleDocument(
            meta = ScheduleMeta(
                term = TermMeta(termName = "T", startDate = "2026-09-01", totalWeeks = 20)
            ),
            timeSlots = TimeSlotTemplates.standard12(),
            courses = listOf(
                Course(
                    id = "", name = "单周课",
                    sessions = listOf(Session("", 1, 1, 2, listOf(1, 3, 5, 7)))
                ),
                Course(
                    id = "", name = "双周课",
                    sessions = listOf(Session("", 1, 3, 4, listOf(2, 4, 6, 8)))
                ),
                Course(
                    id = "", name = "全周课",
                    sessions = listOf(Session("", 2, 1, 2, (1..16).toList()))
                )
            )
        )
    )

    @Test
    fun `all mode follows selected week`() {
        val week1 = WeekFilter.blocks(document, 1, ParityMode.ALL).map { it.course.name }
        assertEquals(listOf("单周课", "全周课"), week1)

        val week2 = WeekFilter.blocks(document, 2, ParityMode.ALL).map { it.course.name }
        assertEquals(listOf("双周课", "全周课"), week2)
    }

    @Test
    fun `odd mode shows odd week layout`() {
        val names = WeekFilter.blocks(document, 1, ParityMode.ODD).map { it.course.name }.toSet()
        assertEquals(setOf("单周课", "全周课"), names)
    }

    @Test
    fun `even mode shows even week layout`() {
        val names = WeekFilter.blocks(document, 1, ParityMode.EVEN).map { it.course.name }.toSet()
        assertEquals(setOf("双周课", "全周课"), names)
    }
}

class TermClockTest {

    @Test
    fun `current week counts from start monday`() {
        assertEquals(1, TermClock.currentWeek("2026-09-01", LocalDate.of(2026, 9, 3)))
        assertEquals(2, TermClock.currentWeek("2026-09-01", LocalDate.of(2026, 9, 8)))
        assertEquals(3, TermClock.currentWeek("2026-09-01", LocalDate.of(2026, 9, 16)))
    }

    @Test
    fun `mondayOf snaps any day to monday`() {
        assertEquals(LocalDate.of(2026, 9, 7), TermClock.mondayOf(LocalDate.of(2026, 9, 12)))
        assertEquals(LocalDate.of(2026, 8, 31), TermClock.mondayOf(LocalDate.of(2026, 9, 1)))
    }
}
