package io.github.zagecn.timetable.webimport

import io.github.zagecn.timetable.data.ImportResult
import io.github.zagecn.timetable.data.ScheduleRepository
import io.github.zagecn.timetable.data.StoreCorruptedException
import io.github.zagecn.timetable.model.TimeSlotTemplates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 【整合对接点 ⑥】把「容器抛上来的 JSON」变成「库里的课表」。
 *
 * 完整链路（对应任务第 3 条）：
 *
 *   CourseWebView.onImported(json, meta)
 *        └─▶ KbImportCoordinator.import(json, school)
 *              ├─ KbPayloadParser   Gson 解析（结构不对 → Failed）
 *              ├─ KbScheduleMapper  补 startDate / termName / 周次兜底 → ScheduleDocument
 *              └─ ScheduleRepository.importDocument(..., replaceAll = false)
 *                                    ← D 模块原有的加密入库 + 合并策略（D3）
 *
 * 这里不写文件、不加密、不改 WebView 状态：入库完全复用 D 模块，
 * WebView 的生命周期仍由 CourseWebActivity 管。
 */
class KbImportCoordinator(
    private val repository: ScheduleRepository,
    private val parser: KbPayloadParser = KbPayloadParser(),
    private val mapper: KbScheduleMapper = KbScheduleMapper()
) {

    sealed class Outcome {
        /** 入库成功：[result] 里有新增 / 更新 / 保留的条数，用来给用户一句准确的反馈 */
        data class Saved(val result: ImportResult, val mapped: KbScheduleMapper.Mapped) : Outcome()

        /** 抓到了但页面里没有课程（还没进课表页 / 课表没渲染完） */
        data class Empty(val message: String) : Outcome()

        /** 解析或保存失败 */
        data class Failed(val message: String) : Outcome()
    }

    suspend fun import(envelopeJson: String, school: SchoolProfile?): Outcome =
        withContext(Dispatchers.Default) {
            try {
                when (val parsed = parser.parse(envelopeJson)) {
                    is KbPayloadParser.Result.Empty -> Outcome.Empty(parsed.message)

                    is KbPayloadParser.Result.Failure -> Outcome.Failed(parsed.message)

                    is KbPayloadParser.Result.Success -> {
                        // 已有课表：只用来继承「开学日期 / 学期名」这类用户设置过的值
                        val baseline = runCatching { repository.load() }.getOrNull()
                        val ctx = KbScheduleMapper.Context(
                            baseline = baseline,
                            fallbackTerm = repository.defaultMeta().term,
                            defaultTimeSlots = baseline?.timeSlots?.takeIf { it.isNotEmpty() }
                                ?: TimeSlotTemplates.standard12(),
                            entryUrl = school?.entryUrl,
                            schoolId = school?.schoolId,
                            schoolName = school?.schoolName
                        )
                        val mapped = mapper.map(parsed.payload, ctx)

                        if (mapped.courseCount == 0) {
                            Outcome.Empty(
                                "页面里有课表结构，但没有解析出可用的课程。" +
                                    "请等课表显示完整后重试，或改为手动添加课程。"
                            )
                        } else {
                            // D 模块的合并策略（决策 D3）：未编辑的更新、手改过的保留、库里多出来的不删
                            val result = repository.importDocument(mapped.document, replaceAll = false)
                            Outcome.Saved(result, mapped)
                        }
                    }
                }
            } catch (e: StoreCorruptedException) {
                // 本地密文解不开：不能覆盖写，交给用户在课表页按 D 的提示清空重建
                Outcome.Failed("本地课表无法解密，请先在课表页按提示处理后重新导入。")
            } catch (t: Throwable) {
                // 不把异常信息（可能含 URL）带给 UI，只给一句可操作的提示
                Outcome.Failed("课表保存失败，请重试；已保存的课表不受影响。")
            }
        }
}
