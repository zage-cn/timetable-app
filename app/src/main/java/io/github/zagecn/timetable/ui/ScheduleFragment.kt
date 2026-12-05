package io.github.zagecn.timetable.ui

import android.app.DatePickerDialog
import android.content.DialogInterface
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import io.github.zagecn.timetable.R
import io.github.zagecn.timetable.TimetableApp
import io.github.zagecn.timetable.data.PortableCrypto
import io.github.zagecn.timetable.data.ScheduleExportManager
import io.github.zagecn.timetable.data.ScheduleImportManager
import io.github.zagecn.timetable.data.ScheduleRepository
import io.github.zagecn.timetable.data.StoreCorruptedException
import io.github.zagecn.timetable.data.UiSettings
import io.github.zagecn.timetable.databinding.DialogCourseEditBinding
import io.github.zagecn.timetable.databinding.DialogExportBinding
import io.github.zagecn.timetable.databinding.DialogSettingsBinding
import io.github.zagecn.timetable.databinding.FragmentScheduleBinding
import io.github.zagecn.timetable.databinding.SheetCourseListBinding
import io.github.zagecn.timetable.model.Course
import io.github.zagecn.timetable.model.CourseBlock
import io.github.zagecn.timetable.model.ParityMode
import io.github.zagecn.timetable.model.ScheduleDocument
import io.github.zagecn.timetable.model.ScheduleValidator
import io.github.zagecn.timetable.model.Session
import io.github.zagecn.timetable.model.TermClock
import io.github.zagecn.timetable.model.TimeSlotTemplates
import io.github.zagecn.timetable.model.WeekFilter
import io.github.zagecn.timetable.model.WeekTextParser
import io.github.zagecn.timetable.webimport.CourseWebActivity
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * 课表主页面：
 * · 星期 × 节次网格 + 周次切换 + 单双周切换
 * · 手动新增/修改/删除课程、一键清空
 * · 导入 / 导出本地 JSON
 * · 常驻"数据仅在本机"提示
 *
 * 这一层只做三件事：拿数据、渲染、处理用户操作；不写任何加解密与文件 IO。
 */
class ScheduleFragment : Fragment(R.layout.fragment_schedule) {

    private var _binding: FragmentScheduleBinding? = null
    private val binding get() = _binding!!

    private val container by lazy { (requireActivity().application as TimetableApp).container }
    private val repository: ScheduleRepository get() = container.repository

    private lateinit var gridAdapter: ScheduleGridAdapter
    private lateinit var metrics: GridMetrics

    private var document: ScheduleDocument? = null
    private var uiSettings: UiSettings = UiSettings()
    private var selectedWeek: Int = 1
    private var parityMode: ParityMode = ParityMode.ALL
    /**
     * 待写盘的导出内容。R-06 之后可能是明文 JSON，也可能是口令加密后的密文，
     * 所以统一按 ByteArray 传递，不再假设"导出就是一段文本"。
     */
    private var pendingExportPayload: ByteArray? = null
    private var stateRestored: Boolean = false
    private var suppressParityCallback: Boolean = false

    /**
     * 导出目的文件选择器。R-06 引入加密导出后可能出现 .json 与 .json.enc 两种扩展名，
     * 所以 MIME 用通配的任意类型（星号斜杠星号），让系统按我们给的文件名保留后缀，
     * 而不是强行塞一个 .json。
     */
    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
            val payload = pendingExportPayload
            pendingExportPayload = null
            if (uri != null && payload != null) writeExportToUri(uri, payload)
        }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) handleImport(uri)
        }

    /**
     * 【整合对接点 ⑨】首页入口：打开教务抓取页，回来后刷新课表。
     * 抓取页负责 WebView / JS / 解析 / 入库，这里只关心「导入了就重读一次」。
     */
    private val fetchLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == CourseWebActivity.RESULT_IMPORTED) {
                toast(getString(R.string.fetch_result_refreshed))
                reloadAfterImport()
            }
        }

    // ------------------------------------------------------------------ lifecycle

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        _binding = FragmentScheduleBinding.bind(view)
        stateRestored = savedInstanceState != null
        if (savedInstanceState != null) {
            selectedWeek = savedInstanceState.getInt(KEY_WEEK, 1)
            parityMode = runCatching {
                ParityMode.valueOf(savedInstanceState.getString(KEY_PARITY) ?: ParityMode.ALL.name)
            }.getOrDefault(ParityMode.ALL)
        }

        // 边到边适配：顶部让出状态栏与刘海，底部让出手势条。
        // 底部这一条交给常驻提示条自己去吃内边距——它的背景仍然铺到屏幕最下沿，
        // 只是文字被抬起来，避免"贴边"的观感；悬浮按钮同步抬高，免得压到提示条上。
        val fab = binding.fabAdd
        val fabBaseBottomMargin = (fab.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        EdgeToEdge.fitSystemBars(
            root = binding.root,
            bottomInsetTarget = binding.tvLocalOnly,
            onBottomInset = { bottomInset ->
                fab.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                    bottomMargin = fabBaseBottomMargin + bottomInset
                }
            }
        )

        metrics = GridMetrics(
            timeColumnWidth = resources.getDimensionPixelSize(R.dimen.time_column_width),
            dayColumnWidth = resources.getDimensionPixelSize(R.dimen.day_column_width),
            rowHeight = resources.getDimensionPixelSize(R.dimen.slot_row_height),
            gap = resources.getDimensionPixelSize(R.dimen.block_gap)
        )

        setupToolbar()
        setupGrid()
        setupWeekBar()

        binding.fabAdd.setOnClickListener { showCourseEditor(null) }
        binding.btnEmptyAdd.setOnClickListener { showCourseEditor(null) }

        loadAll()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_WEEK, selectedWeek)
        outState.putString(KEY_PARITY, parityMode.name)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    // ------------------------------------------------------------------ 初始化

    private fun setupToolbar() {
        binding.toolbar.inflateMenu(R.menu.menu_schedule)
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_fetch -> {
                    fetchLauncher.launch(CourseWebActivity.newIntent(requireContext()))
                    true
                }
                R.id.action_courses -> {
                    showCourseList()
                    true
                }
                R.id.action_settings -> {
                    showTermSettings()
                    true
                }
                R.id.action_import -> {
                    startImport()
                    true
                }
                R.id.action_export -> {
                    showExportDialog()
                    true
                }
                R.id.action_clear -> {
                    confirmClearAll()
                    true
                }
                else -> false
            }
        }
    }

    private fun setupWeekBar() {
        binding.btnPrevWeek.setOnClickListener { changeWeek(-1) }
        binding.btnNextWeek.setOnClickListener { changeWeek(1) }
        binding.toggleParity.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressParityCallback) return@addOnButtonCheckedListener
            parityMode = when (checkedId) {
                R.id.btnOdd -> ParityMode.ODD
                R.id.btnEven -> ParityMode.EVEN
                else -> ParityMode.ALL
            }
            render()
            persistUiState()
        }
        applyParityToToggle()
    }

    /** 代码里切换按钮时不要触发监听，否则会把"上次浏览的周次"覆盖成 1。 */
    private fun applyParityToToggle() {
        suppressParityCallback = true
        binding.toggleParity.check(
            when (parityMode) {
                ParityMode.ODD -> R.id.btnOdd
                ParityMode.EVEN -> R.id.btnEven
                ParityMode.ALL -> R.id.btnAll
            }
        )
        suppressParityCallback = false
    }

    private fun setupGrid() {
        gridAdapter = ScheduleGridAdapter(metrics) { block -> showCourseEditor(block.course) }
        val layoutManager = TimetableLayoutManager()
        // LayoutManager 拿不到公开的 adapter，需要显式注入（见 TimetableLayoutManager.hostAdapter）
        layoutManager.hostAdapter = gridAdapter
        binding.timetableRecycler.layoutManager = layoutManager
        binding.timetableRecycler.adapter = gridAdapter
        binding.timetableRecycler.heightProvider = { width -> gridAdapter.contentHeight(width) }
        binding.timetableRecycler.updateLayoutParams { width = metrics.totalWidth }
        buildHeaderRow()
    }

    private fun buildHeaderRow() {
        binding.headerRow.removeAllViews()
        binding.headerRow.addView(headerCell(getString(R.string.column_time), metrics.timeColumnWidth))
        resources.getStringArray(R.array.weekday_names).forEach { name ->
            binding.headerRow.addView(headerCell(name, metrics.dayColumnWidth))
        }
    }

    private fun headerCell(text: String, width: Int): TextView {
        val cell = layoutInflater.inflate(R.layout.item_header_cell, binding.headerRow, false) as TextView
        cell.text = text
        cell.layoutParams = LinearLayout.LayoutParams(
            width,
            resources.getDimensionPixelSize(R.dimen.header_height)
        )
        return cell
    }

    private fun loadAll() {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) { repository.load() }
                document = loaded
                uiSettings = withContext(Dispatchers.IO) { repository.loadUiSettings() }

                val total = loaded?.meta?.term?.totalWeeks ?: 20
                if (!stateRestored) {
                    parityMode = runCatching { ParityMode.valueOf(uiSettings.parityMode) }
                        .getOrDefault(ParityMode.ALL)
                    selectedWeek = uiSettings.lastViewedWeek.takeIf { it in 1..total }
                        ?: TermClock.currentWeek(loaded?.meta?.term?.startDate).coerceIn(1, total)
                }
                applyParityToToggle()
                render()
                if (!uiSettings.privacyAccepted) showOnboarding()
            } catch (e: StoreCorruptedException) {
                showCorruptedDialog(e.message ?: getString(R.string.error_store_corrupted))
            } catch (e: Exception) {
                toast(getString(R.string.error_load_failed, e.message ?: ""))
            }
        }
    }

    // ------------------------------------------------------------------ 渲染

    private fun render() {
        val doc = document
        val totalWeeks = doc?.meta?.term?.totalWeeks ?: 20
        if (selectedWeek !in 1..totalWeeks) selectedWeek = selectedWeek.coerceIn(1, totalWeeks)

        binding.tvWeek.text = getString(R.string.week_label, selectedWeek, totalWeeks)

        val slots = doc?.timeSlots?.takeIf { it.isNotEmpty() } ?: TimeSlotTemplates.standard12()
        val blocks: List<CourseBlock> =
            if (doc == null) emptyList() else WeekFilter.blocks(doc, selectedWeek, parityMode)

        gridAdapter.submit(slots, blocks)
        binding.timetableRecycler.isVisible = blocks.isNotEmpty()
        binding.emptyView.isVisible = blocks.isEmpty()
        val hasAnyCourse = doc != null && doc.courses.isNotEmpty()
        binding.tvEmptyTitle.setText(if (hasAnyCourse) R.string.empty_this_week_title else R.string.empty_title)
        binding.tvEmptyHint.text = if (hasAnyCourse) {
            getString(R.string.empty_this_week)
        } else {
            getString(R.string.empty_desc)
        }

        val conflicts: List<ScheduleValidator.Conflict> = when {
            doc == null -> emptyList()
            parityMode == ParityMode.ALL -> ScheduleValidator.findConflicts(doc, selectedWeek)
            else -> ScheduleValidator.findConflicts(doc)
        }
        binding.tvConflict.isVisible = conflicts.isNotEmpty()
        if (conflicts.isNotEmpty()) {
            binding.tvConflict.text = getString(R.string.conflict_notice, conflicts.size)
        }
    }

    private fun changeWeek(delta: Int) {
        val total = document?.meta?.term?.totalWeeks ?: 20
        selectedWeek = (selectedWeek + delta).coerceIn(1, total)
        render()
        persistUiState()
    }

    private fun persistUiState() {
        val snapshot = uiSettings.copy(
            parityMode = parityMode.name,
            lastViewedWeek = selectedWeek
        )
        uiSettings = snapshot
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) { repository.saveUiSettings(snapshot) } }
        }
    }

    // ------------------------------------------------------------------ 首次告知

    private fun showOnboarding() {
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.onboarding_title)
            .setMessage(R.string.onboarding_message)
            .setCancelable(false)
            .setNegativeButton(R.string.onboarding_decline) { _, _ -> requireActivity().finishAffinity() }
            .setPositiveButton(R.string.onboarding_agree) { _, _ ->
                uiSettings = uiSettings.copy(privacyAccepted = true)
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching { withContext(Dispatchers.IO) { repository.saveUiSettings(uiSettings) } }
                }
            }
            .create()
        dialog.show()
    }

    private fun showCorruptedDialog(message: String) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.corrupted_title)
            .setMessage(getString(R.string.corrupted_message, message))
            .setCancelable(false)
            .setNegativeButton(R.string.corrupted_exit) { _, _ -> requireActivity().finishAffinity() }
            .setPositiveButton(R.string.corrupted_rebuild) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching { withContext(Dispatchers.IO) { repository.clearAll() } }
                        .onSuccess {
                            document = null
                            render()
                            toast(getString(R.string.clear_done))
                        }
                        .onFailure { toast(getString(R.string.clear_failed)) }
                }
            }
            .show()
    }

    // ------------------------------------------------------------------ 课程编辑

    private fun showCourseEditor(original: Course?) {
        val doc = document ?: repository.emptyDocument()
        val slots = doc.timeSlots.ifEmpty { TimeSlotTemplates.standard12() }
        val dialogBinding = DialogCourseEditBinding.inflate(layoutInflater)

        dialogBinding.spinnerDay.adapter = stringAdapter(resources.getStringArray(R.array.weekday_names).toList())
        val slotLabels = slots.map { getString(R.string.slot_label, it.index, it.start, it.end) }
        dialogBinding.spinnerStart.adapter = stringAdapter(slotLabels)
        dialogBinding.spinnerEnd.adapter = stringAdapter(slotLabels)

        val anchorSession = original?.sessions?.minWithOrNull(compareBy({ it.dayOfWeek }, { it.startSlot }))
        if (original != null) {
            dialogBinding.etName.setText(original.name)
            dialogBinding.etTeacher.setText(original.teacher.orEmpty())
            dialogBinding.etLocation.setText(original.location.orEmpty())
            dialogBinding.etNote.setText(original.note.orEmpty())
            dialogBinding.spinnerDay.setSelection(((anchorSession?.dayOfWeek ?: 1) - 1).coerceIn(0, 6))
            val startIndex = slots.indexOfFirst { it.index == (anchorSession?.startSlot ?: 1) }.coerceAtLeast(0)
            val endIndex = slots.indexOfFirst { it.index == (anchorSession?.endSlot ?: slots[startIndex].index) }
                .coerceIn(startIndex, slots.lastIndex)
            dialogBinding.spinnerStart.setSelection(startIndex)
            dialogBinding.spinnerEnd.setSelection(endIndex)
            dialogBinding.etWeeks.setText(
                WeekTextParser.format(anchorSession?.weeks.orEmpty(), anchorSession?.weekParity ?: "all")
            )
            dialogBinding.tvMultiSessionHint.isVisible = original.sessions.size > 1
        } else {
            dialogBinding.spinnerDay.setSelection(0)
            dialogBinding.spinnerStart.setSelection(0)
            dialogBinding.spinnerEnd.setSelection(0)
            dialogBinding.etWeeks.setText("1-${doc.meta.term.totalWeeks}")
        }

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (original == null) R.string.course_add else R.string.course_edit)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save, null)
            .create()

        if (original != null) {
            dialog.setButton(DialogInterface.BUTTON_NEUTRAL, getString(R.string.action_delete)) { _, _ -> }
        }

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = dialogBinding.etName.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    dialogBinding.tilName.error = getString(R.string.error_name_required)
                    return@setOnClickListener
                }
                dialogBinding.tilName.error = null

                val startSlot = slots[dialogBinding.spinnerStart.selectedItemPosition].index
                val endSlot = slots[dialogBinding.spinnerEnd.selectedItemPosition].index
                if (endSlot < startSlot) {
                    toast(getString(R.string.error_slot_order))
                    return@setOnClickListener
                }

                val parsed = WeekTextParser.parse(
                    dialogBinding.etWeeks.text?.toString(),
                    doc.meta.term.totalWeeks
                )
                if (parsed == null || parsed.weeks.isEmpty()) {
                    dialogBinding.tilWeeks.error = getString(R.string.error_weeks)
                    return@setOnClickListener
                }
                dialogBinding.tilWeeks.error = null

                val edited = buildEditedCourse(original, name, dialogBinding, startSlot, endSlot, parsed)
                dialog.dismiss()
                saveCourse(edited, original?.id)
            }

            if (original != null) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    dialog.dismiss()
                    confirmDelete(original)
                }
            }
        }
        dialog.show()
    }

    private fun buildEditedCourse(
        original: Course?,
        name: String,
        form: DialogCourseEditBinding,
        startSlot: Int,
        endSlot: Int,
        parsed: WeekTextParser.Parsed
    ): Course {
        val newSession = Session(
            sessionId = "",
            dayOfWeek = form.spinnerDay.selectedItemPosition + 1,
            startSlot = startSlot,
            endSlot = endSlot,
            weeks = parsed.weeks,
            weekParity = parsed.parity,
            rawWeekText = parsed.raw
        )
        // 多时段课程：这里只替换"第一个时段"，其余时段原样保留，避免编辑一次丢掉别的上课时间
        val oldSessions = original?.sessions.orEmpty()
        val anchor = oldSessions.minWithOrNull(compareBy({ it.dayOfWeek }, { it.startSlot }))
        val sessions = if (anchor == null) {
            listOf(newSession)
        } else {
            listOf(newSession) + oldSessions.filter { it !== anchor }
        }

        val base = original ?: Course(id = "", name = name)
        return base.copy(
            name = name,
            teacher = presentOrNull(form.etTeacher.text?.toString()),
            location = presentOrNull(form.etLocation.text?.toString()),
            note = presentOrNull(form.etNote.text?.toString()),
            userEdited = true,
            sessions = sessions
        )
    }

    private fun saveCourse(course: Course, originalId: String?) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) { repository.upsertCourse(course, originalId) } }
                .onSuccess {
                    document = it
                    render()
                    persistUiState()
                    toast(getString(R.string.saved))
                }
                .onFailure { toast(getString(R.string.error_save_failed, it.message ?: "")) }
        }
    }

    private fun confirmDelete(course: Course) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.delete_title)
            .setMessage(getString(R.string.delete_message, course.name))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_delete) { _, _ -> deleteCourse(course.id) }
            .show()
    }

    private fun deleteCourse(courseId: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) { repository.deleteCourse(courseId) } }
                .onSuccess {
                    document = it
                    render()
                    toast(getString(R.string.deleted))
                }
                .onFailure { toast(getString(R.string.error_save_failed, it.message ?: "")) }
        }
    }

    private fun confirmClearAll() {
        val count = document?.courses?.size ?: 0
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.clear_title)
            .setMessage(getString(R.string.clear_message, count))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_clear) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching { withContext(Dispatchers.IO) { repository.clearAll() } }
                        .onSuccess { cleared ->
                            if (cleared) {
                                document = null
                                render()
                                toast(getString(R.string.clear_done))
                            } else {
                                toast(getString(R.string.clear_failed))
                            }
                        }
                        .onFailure { toast(getString(R.string.clear_failed)) }
                }
            }
            .show()
    }

    // ------------------------------------------------------------------ 课程列表

    private fun showCourseList() {
        val doc = document
        if (doc == null || doc.courses.isEmpty()) {
            toast(getString(R.string.empty_no_course))
            return
        }
        val sheetBinding = SheetCourseListBinding.inflate(layoutInflater)
        val sheet = BottomSheetDialog(requireContext())
        sheet.setContentView(sheetBinding.root)

        val adapter = CourseListAdapter(
            onClick = { course ->
                sheet.dismiss()
                showCourseEditor(course)
            },
            onLongClick = { course ->
                sheet.dismiss()
                confirmDelete(course)
            }
        )
        sheetBinding.recycler.layoutManager = LinearLayoutManager(requireContext())
        sheetBinding.recycler.adapter = adapter
        sheetBinding.tvCount.text = getString(R.string.course_count, doc.courses.size)
        adapter.submitList(doc.courses.sortedBy { it.name })
        sheet.show()
    }

    // ------------------------------------------------------------------ 学期设置

    private fun showTermSettings() {
        val doc = document ?: repository.emptyDocument()
        val form = DialogSettingsBinding.inflate(layoutInflater)
        form.etTermName.setText(doc.meta.term.termName)
        form.etTotalWeeks.setText(doc.meta.term.totalWeeks.toString())

        var pickedStart = doc.meta.term.startDate
        form.tvStartDate.text = pickedStart
        form.tvStartDate.setOnClickListener {
            val current = TermClock.parseDate(pickedStart) ?: LocalDate.now()
            DatePickerDialog(
                requireContext(),
                { _, year, month, day ->
                    pickedStart = LocalDate.of(year, month + 1, day).toString()
                    form.tvStartDate.text = pickedStart
                },
                current.year,
                current.monthValue - 1,
                current.dayOfMonth
            ).show()
        }

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.term_settings_title)
            .setView(form.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val total = form.etTotalWeeks.text?.toString()?.trim()?.toIntOrNull()
                if (total == null || total !in 1..30) {
                    form.tilTotalWeeks.error = getString(R.string.error_total_weeks)
                    return@setOnClickListener
                }
                form.tilTotalWeeks.error = null
                dialog.dismiss()
                saveTerm(form.etTermName.text?.toString().orEmpty(), pickedStart, total)
            }
        }
        dialog.show()
    }

    private fun saveTerm(termName: String, startDate: String, totalWeeks: Int) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.updateTerm(termName, startDate, totalWeeks) }
            }.onSuccess {
                document = it
                selectedWeek = TermClock.currentWeek(it.meta.term.startDate).coerceIn(1, it.meta.term.totalWeeks)
                render()
                persistUiState()
                toast(getString(R.string.term_saved))
            }.onFailure {
                toast(getString(R.string.error_save_failed, it.message ?: ""))
            }
        }
    }

    // ------------------------------------------------------------------ 导出

    private fun showExportDialog() {
        val doc = document
        if (doc == null || doc.courses.isEmpty()) {
            toast(getString(R.string.empty_no_course))
            return
        }
        val form = DialogExportBinding.inflate(layoutInflater)
        form.cbTeacher.isChecked = uiSettings.lastExportIncludeTeacher
        form.cbLocation.isChecked = uiSettings.lastExportIncludeLocation
        form.cbEncrypt.isChecked = uiSettings.lastExportEncrypted
        form.tilPassword.isVisible = form.cbEncrypt.isChecked
        form.cbEncrypt.setOnCheckedChangeListener { _, checked ->
            form.tilPassword.isVisible = checked
            if (!checked) form.tilPassword.error = null
        }

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.export_title)
            .setView(form.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setNeutralButton(R.string.export_choose_location, null)
            .setPositiveButton(R.string.export_to_downloads, null)
            .create()

        dialog.setOnShowListener {
            val buildOptions = {
                ScheduleExportManager.Options(
                    includeTeacher = form.cbTeacher.isChecked,
                    includeLocation = form.cbLocation.isChecked
                )
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val password = resolvePassword(form) ?: return@setOnClickListener
                val options = buildOptions()
                rememberExportOptions(options, form.cbEncrypt.isChecked)
                dialog.dismiss()
                startExport(password) { exportToDownloads(doc, options, password) }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val password = resolvePassword(form) ?: return@setOnClickListener
                val options = buildOptions()
                rememberExportOptions(options, form.cbEncrypt.isChecked)
                dialog.dismiss()
                startExport(password) { startExportWithPicker(doc, options, password) }
            }
        }
        dialog.show()
    }

    /**
     * 取口令。返回 null 表示"表单还没填对，别关对话框"。
     * value 为 null 表示明文导出；非 null 表示用该口令加密。
     */
    private fun resolvePassword(form: DialogExportBinding): PasswordChoice? {
        if (!form.cbEncrypt.isChecked) return PasswordChoice(null)
        val text = form.etPassword.text?.toString().orEmpty()
        if (text.length < PortableCrypto.MIN_PASSWORD_LENGTH) {
            form.tilPassword.error =
                getString(R.string.export_password_too_short, PortableCrypto.MIN_PASSWORD_LENGTH)
            return null
        }
        form.tilPassword.error = null
        return PasswordChoice(text.toCharArray())
    }

    /** 导出时的一次性口令容器：是 CharArray 才能用完擦掉，String 做不到 */
    private class PasswordChoice(val value: CharArray?) {
        val needsEncryption: Boolean get() = value != null
        val isPlaintext: Boolean get() = value == null

        fun wipe() {
            value?.fill('\u0000')
        }
    }

    /**
     * 明文导出前的一次确认（R-06）。
     * 导出到公共目录的文件不受应用沙箱保护，别的应用、云同步、文件管理器都能读，
     * 所以"要不要加密"必须是用户有意识的选择，而不是默认静默发生。
     */
    private fun startExport(
        password: PasswordChoice,
        onProceed: () -> Unit
    ) {
        if (!password.isPlaintext) {
            onProceed()
            return
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.export_plain_title)
            .setMessage(R.string.export_plain_message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.export_plain_continue) { _, _ -> onProceed() }
            .show()
    }

    private fun rememberExportOptions(
        options: ScheduleExportManager.Options,
        encrypted: Boolean
    ) {
        uiSettings = uiSettings.copy(
            lastExportIncludeTeacher = options.includeTeacher,
            lastExportIncludeLocation = options.includeLocation,
            lastExportEncrypted = encrypted
        )
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) { repository.saveUiSettings(uiSettings) } }
        }
    }

    private fun exportToDownloads(
        doc: ScheduleDocument,
        options: ScheduleExportManager.Options,
        password: PasswordChoice
    ) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val encrypted = password.needsEncryption
                val fileName = container.exportManager.suggestedFileName(doc, encrypted)
                val payload = withContext(Dispatchers.IO) {
                    container.exportManager.buildPayload(doc, options, password.value)
                }
                val uri = withContext(Dispatchers.IO) {
                    container.exportManager.writeToDownloads(
                        payload,
                        fileName,
                        container.exportManager.mimeType(encrypted)
                    )
                }
                if (uri == null) {
                    // Android 9 及以下没有 MediaStore.Downloads，走系统文件选择器
                    startExportWithPicker(doc, options, password, payload)
                } else {
                    toast(getString(R.string.export_success, fileName))
                }
            } catch (t: Throwable) {
                toast(getString(R.string.export_failed, t.message ?: ""))
            } finally {
                password.wipe()
            }
        }
    }

    private fun startExportWithPicker(
        doc: ScheduleDocument,
        options: ScheduleExportManager.Options,
        password: PasswordChoice,
        preparedPayload: ByteArray? = null
    ) {
        val fileName = container.exportManager.suggestedFileName(doc, password.needsEncryption)
        if (preparedPayload != null) {
            pendingExportPayload = preparedPayload
            exportLauncher.launch(fileName)
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val payload = withContext(Dispatchers.IO) {
                    container.exportManager.buildPayload(doc, options, password.value)
                }
                pendingExportPayload = payload
                exportLauncher.launch(fileName)
            } catch (t: Throwable) {
                toast(getString(R.string.export_failed, t.message ?: ""))
            } finally {
                password.wipe()
            }
        }
    }

    private fun writeExportToUri(uri: Uri, payload: ByteArray) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) { container.exportManager.writeToUri(uri, payload) } }
                .onSuccess { toast(R.string.export_success_generic) }
                .onFailure { toast(getString(R.string.export_failed, it.message ?: "")) }
        }
    }

    // ------------------------------------------------------------------ 导入

    private fun startImport() {
        importLauncher.launch(arrayOf(MIME_JSON, "text/plain", "application/octet-stream"))
    }

    private fun handleImport(uri: Uri) {
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = container.importManager.readText(uri)
                    container.importManager.parse(text)
                }.getOrElse { ScheduleImportManager.Result.Failure(it.message ?: "读取失败") }
            }
            when (result) {
                is ScheduleImportManager.Result.Failure ->
                    toast(getString(R.string.import_failed, result.message))
                is ScheduleImportManager.Result.Success -> askMergeStrategy(result.document)
            }
        }
    }

    private fun askMergeStrategy(incoming: ScheduleDocument) {
        val current = document
        if (current == null || current.courses.isEmpty()) {
            applyImport(incoming, replaceAll = true)
            return
        }
        if (current.meta.term.termName != incoming.meta.term.termName) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.import_term_mismatch_title)
                .setMessage(
                    getString(
                        R.string.import_term_mismatch_message,
                        current.meta.term.termName,
                        incoming.meta.term.termName
                    )
                )
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_continue) { _, _ -> applyImport(incoming, replaceAll = true) }
                .show()
            return
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.import_strategy_title)
            .setItems(
                arrayOf(
                    getString(R.string.import_strategy_merge),
                    getString(R.string.import_strategy_replace)
                )
            ) { _, which ->
                applyImport(incoming, replaceAll = which == 1)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun applyImport(incoming: ScheduleDocument, replaceAll: Boolean) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.importDocument(incoming, replaceAll) }
            }.onSuccess { result ->
                document = result.document
                render()
                persistUiState()
                toast(
                    getString(
                        R.string.import_success,
                        result.document.courses.size,
                        result.added,
                        result.updated,
                        result.keptEdited
                    )
                )
            }.onFailure {
                toast(getString(R.string.import_failed, it.message ?: ""))
            }
        }
    }

    // ------------------------------------------------------------------ 工具

    private fun stringAdapter(items: List<String>): ArrayAdapter<String> =
        ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, items).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun presentOrNull(text: String?): String? = text?.trim()?.takeIf { it.isNotEmpty() }

    private fun toast(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    private fun toast(resId: Int) {
        toast(getString(resId))
    }

    /**
     * 抓取页返回后重读数据。
     * D 模块的页面是「onViewCreated 里 loadAll() 一次」的模型，没有 LiveData/Flow，
     * 所以这里直接重建自己，等价于重新进入课表页（不动存储层，也不改渲染逻辑）。
     */
    private fun reloadAfterImport() {
        if (!isAdded) return
        parentFragmentManager.beginTransaction()
            .replace(R.id.fragment_container, ScheduleFragment())
            // 抓取页返回时本页可能已 onSaveInstanceState，用允许状态丢失的提交避免崩溃
            .commitAllowingStateLoss()
    }

    companion object {
        private const val MIME_JSON = "application/json"
        private const val KEY_WEEK = "key_week"
        private const val KEY_PARITY = "key_parity"
    }
}
