package io.github.zagecn.timetable.model

/** 作息配置模板：用户可在设置里换模板，也可以后续做逐节自定义。 */
object TimeSlotTemplates {

    fun standard12(): List<TimeSlot> = listOf(
        slot(1, "第1节", "08:00", "08:45", "am"),
        slot(2, "第2节", "08:55", "09:40", "am"),
        slot(3, "第3节", "10:00", "10:45", "am"),
        slot(4, "第4节", "10:55", "11:40", "am"),
        slot(5, "第5节", "14:00", "14:45", "pm"),
        slot(6, "第6节", "14:55", "15:40", "pm"),
        slot(7, "第7节", "16:00", "16:45", "pm"),
        slot(8, "第8节", "16:55", "17:40", "pm"),
        slot(9, "第9节", "19:00", "19:45", "night"),
        slot(10, "第10节", "19:55", "20:40", "night"),
        slot(11, "第11节", "20:50", "21:35", "night"),
        slot(12, "第12节", "21:45", "22:30", "night")
    )

    fun standard10(): List<TimeSlot> = listOf(
        slot(1, "第1节", "08:00", "08:45", "am"),
        slot(2, "第2节", "08:55", "09:40", "am"),
        slot(3, "第3节", "10:00", "10:45", "am"),
        slot(4, "第4节", "10:55", "11:40", "am"),
        slot(5, "第5节", "14:00", "14:45", "pm"),
        slot(6, "第6节", "14:55", "15:40", "pm"),
        slot(7, "第7节", "16:00", "16:45", "pm"),
        slot(8, "第8节", "16:55", "17:40", "pm"),
        slot(9, "第9节", "19:00", "19:45", "night"),
        slot(10, "第10节", "19:55", "20:40", "night")
    )

    private fun slot(index: Int, name: String, start: String, end: String, period: String) =
        TimeSlot(index = index, name = name, start = start, end = end, period = period)
}
