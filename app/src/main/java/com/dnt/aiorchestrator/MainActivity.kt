package com.dnt.aiorchestrator

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.content.Intent
import android.os.Environment
import android.provider.MediaStore
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.dnt.aiorchestrator.engine.OrchestratorEngine
import com.dnt.aiorchestrator.model.AiSlot
import com.dnt.aiorchestrator.model.CycleStage
import com.dnt.aiorchestrator.model.LoopCycleCard
import com.dnt.aiorchestrator.model.PreferredGeminiModel
import com.dnt.aiorchestrator.model.PreferredWebMode
import com.dnt.aiorchestrator.model.RoadmapStage
import com.dnt.aiorchestrator.model.SlotProfileConfig
import com.dnt.aiorchestrator.model.SlotWorkStyle
import com.dnt.aiorchestrator.model.WorkMode
import com.dnt.aiorchestrator.service.OrchestratorForegroundService
import com.dnt.aiorchestrator.storage.PrefsManager
import com.dnt.aiorchestrator.storage.ProjectStore
import com.dnt.aiorchestrator.updater.AppUpdateManager
import com.dnt.aiorchestrator.web.AiWebBridge
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), OrchestratorEngine.EngineListener {

    private lateinit var prefs: PrefsManager
    private lateinit var projectStore: ProjectStore
    private lateinit var webBridge: AiWebBridge
    private lateinit var engine: OrchestratorEngine
    private lateinit var updateManager: AppUpdateManager

    private var activeWebSlot: AiSlot = AiSlot.SLOT_1
    private var editingConfigSlot: AiSlot = AiSlot.SLOT_1
    private var pipelineJob: Job? = null
    private val logBuilder = StringBuilder()

    // Panels & Tabs
    private lateinit var panelStudio: ScrollView
    private lateinit var panelWebViews: LinearLayout
    private lateinit var panelLogs: LinearLayout
    private lateinit var panelSettings: ScrollView

    private lateinit var tabStudio: Button
    private lateinit var tabWebViews: Button
    private lateinit var tabLogs: Button
    private lateinit var tabSettings: Button

    // Header & Studio views
    private lateinit var tvHeaderStatus: TextView
    private lateinit var btnModeNew: Button
    private lateinit var btnModeContinue: Button
    private lateinit var tvModeDescription: TextView
    private lateinit var tvRoleAssignmentSummary: TextView
    private lateinit var etMasterGoal: EditText
    private lateinit var etProjectRules: EditText
    private lateinit var btnCycleMinus: Button
    private lateinit var etStudioMaxCycles: EditText
    private lateinit var btnCyclePlus: Button
    private lateinit var cbRunFullCycles: CheckBox
    private lateinit var btnStartAuto: Button
    private lateinit var btnStopAuto: Button
    private lateinit var tvPhaseBadge: TextView
    private lateinit var progressPipeline: ProgressBar
    private lateinit var tvLiveStepDetail: TextView
    private lateinit var tvRoadmapPreview: TextView
    private lateinit var containerCycleCards: LinearLayout

    // WebViews Hub
    private lateinit var containerSlotButtons: LinearLayout
    private lateinit var frameWebViewPool: FrameLayout
    private lateinit var spinnerProvider: Spinner

    // Logs & Saved Projects
    private lateinit var containerSavedProjects: LinearLayout
    private lateinit var containerZipHistory: LinearLayout
    private lateinit var tvLogConsole: TextView
    private lateinit var scrollLogs: ScrollView

    // Settings
    private lateinit var spinnerManagerSlot: Spinner
    private lateinit var spinnerCoderSlot: Spinner
    private lateinit var tvSettingsRolePreview: TextView
    private lateinit var etMaxCycles: EditText
    private lateinit var etStableSeconds: EditText

    // Per-Slot Default Config Views
    private lateinit var spinnerConfigSlot: Spinner
    private lateinit var etSlotUrl: EditText
    private lateinit var spinnerSlotStyle: Spinner
    private lateinit var spinnerSlotModel: Spinner
    private lateinit var spinnerSlotWebMode: Spinner
    private lateinit var etSlotCustomNote: EditText
    private lateinit var tvCurrentAppVersion: TextView
    private lateinit var cbAutoUpdate: CheckBox
    private lateinit var tvUpdateStatus: TextView
    private lateinit var btnCheckUpdateNow: Button

    private var ignoreProviderSpinner = false
    private var ignoreRoleSpinners = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = PrefsManager(this)
        projectStore = ProjectStore(this)
        webBridge = AiWebBridge(this) { msg -> onLog(msg) }
        engine = OrchestratorEngine(webBridge, prefs, projectStore, this)
        updateManager = AppUpdateManager(this)

        bindViews()
        setupWebViewPool()
        setupProviderSpinner()
        setupRoleSpinners()
        setupPerSlotConfigSpinners()
        loadGeneralSettingsIntoUi()
        loadPerSlotConfigIntoUi(AiSlot.SLOT_1)
        updateWorkModeUi()
        renderSlotButtons()
        renderSavedProjects()
        bindClickListeners()
        requestNotificationPermissionIfNeeded()

        switchTab(0)
        scheduleSilentUpdateCheck()
        selectWebSlot(AiSlot.SLOT_1)
    }

    private fun bindViews() {
        panelStudio = findViewById(R.id.panelStudio)
        panelWebViews = findViewById(R.id.panelWebViews)
        panelLogs = findViewById(R.id.panelLogs)
        panelSettings = findViewById(R.id.panelSettings)

        tabStudio = findViewById(R.id.tabStudio)
        tabWebViews = findViewById(R.id.tabWebViews)
        tabLogs = findViewById(R.id.tabLogs)
        tabSettings = findViewById(R.id.tabSettings)

        tvHeaderStatus = findViewById(R.id.tvHeaderStatus)
        btnModeNew = findViewById(R.id.btnModeNew)
        btnModeContinue = findViewById(R.id.btnModeContinue)
        tvModeDescription = findViewById(R.id.tvModeDescription)
        tvRoleAssignmentSummary = findViewById(R.id.tvRoleAssignmentSummary)
        etMasterGoal = findViewById(R.id.etMasterGoal)
        etProjectRules = findViewById(R.id.etProjectRules)
        btnCycleMinus = findViewById(R.id.btnCycleMinus)
        etStudioMaxCycles = findViewById(R.id.etStudioMaxCycles)
        btnCyclePlus = findViewById(R.id.btnCyclePlus)
        cbRunFullCycles = findViewById(R.id.cbRunFullCycles)
        etProjectRules.setText(prefs.lastProjectRules)
        etProjectRules.setOnTouchListener { v, event ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
        etMasterGoal.setOnTouchListener { v, event ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
        btnStartAuto = findViewById(R.id.btnStartAuto)
        btnStopAuto = findViewById(R.id.btnStopAuto)
        tvPhaseBadge = findViewById(R.id.tvPhaseBadge)
        progressPipeline = findViewById(R.id.progressPipeline)
        tvLiveStepDetail = findViewById(R.id.tvLiveStepDetail)
        tvRoadmapPreview = findViewById(R.id.tvRoadmapPreview)
        containerCycleCards = findViewById(R.id.containerCycleCards)

        containerSlotButtons = findViewById(R.id.containerSlotButtons)
        frameWebViewPool = findViewById(R.id.frameWebViewPool)
        spinnerProvider = findViewById(R.id.spinnerProvider)

        containerSavedProjects = findViewById(R.id.containerSavedProjects)
        containerZipHistory = findViewById(R.id.containerZipHistory)
        tvLogConsole = findViewById(R.id.tvLogConsole)
        scrollLogs = findViewById(R.id.scrollLogs)

        spinnerManagerSlot = findViewById(R.id.spinnerManagerSlot)
        spinnerCoderSlot = findViewById(R.id.spinnerCoderSlot)
        tvSettingsRolePreview = findViewById(R.id.tvSettingsRolePreview)
        etMaxCycles = findViewById(R.id.etMaxCycles)
        etStableSeconds = findViewById(R.id.etStableSeconds)

        spinnerConfigSlot = findViewById(R.id.spinnerConfigSlot)
        etSlotUrl = findViewById(R.id.etSlotUrl)
        spinnerSlotStyle = findViewById(R.id.spinnerSlotStyle)
        spinnerSlotModel = findViewById(R.id.spinnerSlotModel)
        spinnerSlotWebMode = findViewById(R.id.spinnerSlotWebMode)
        etSlotCustomNote = findViewById(R.id.etSlotCustomNote)
        tvCurrentAppVersion = findViewById(R.id.tvCurrentAppVersion)
        cbAutoUpdate = findViewById(R.id.cbAutoUpdate)
        tvUpdateStatus = findViewById(R.id.tvUpdateStatus)
        btnCheckUpdateNow = findViewById(R.id.btnCheckUpdateNow)
    }

    private fun setupWebViewPool() {
        val slots = prefs.getActiveSlots()
        for (slot in slots) {
            if (webBridge.getWebView(slot) == null) {
                val wv = webBridge.createOrGetWebView(slot, prefs.getUrlForSlot(slot))
                wv.layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                wv.visibility = if (slot == activeWebSlot) View.VISIBLE else View.INVISIBLE
                frameWebViewPool.addView(wv)
            }
        }
        tabWebViews.text = "Các AI (${slots.size})"
    }

    private fun renderSlotButtons() {
        containerSlotButtons.removeAllViews()
        val slots = prefs.getActiveSlots()
        val activeBg = ContextCompat.getColor(this, R.color.primary)
        val idleBg = Color.parseColor("#CBD5E1")

        for (slot in slots) {
            val isSelected = slot == activeWebSlot
            val btn = Button(this).apply {
                text = prefs.getRoleDisplayName(slot)
                isAllCaps = false
                textSize = 11f
                setPadding(22, 4, 22, 4)
                minWidth = 0
                minimumWidth = 0
                setBackgroundColor(if (isSelected) activeBg else idleBg)
                setTextColor(if (isSelected) Color.WHITE else Color.parseColor("#1E293B"))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    96
                )
                lp.marginEnd = 10
                layoutParams = lp
                setOnClickListener { selectWebSlot(slot) }
            }
            containerSlotButtons.addView(btn)
        }

        if (prefs.activeSlotCount < AiSlot.entries.size) {
            val addBtn = Button(this).apply {
                text = "+ Thêm AI (${prefs.activeSlotCount}/${AiSlot.entries.size})"
                isAllCaps = false
                textSize = 11f
                setPadding(22, 4, 22, 4)
                minWidth = 0
                minimumWidth = 0
                setBackgroundColor(Color.parseColor("#10B981"))
                setTextColor(Color.WHITE)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    96
                )
                lp.marginEnd = 8
                layoutParams = lp
                setOnClickListener {
                    prefs.activeSlotCount = prefs.activeSlotCount + 1
                    setupWebViewPool()
                    val newSlot = prefs.getActiveSlots().last()
                    selectWebSlot(newSlot)
                    updateWorkModeUi()
                    toast("Đã thêm ${newSlot.shortLabel} (tổng ${prefs.activeSlotCount} AI • ${prefs.getSpecialistSlots().size} Chuyên gia)!")
                }
            }
            containerSlotButtons.addView(addBtn)
        }

        if (prefs.activeSlotCount > 3) {
            val removeBtn = Button(this).apply {
                text = "- Bớt 1 AI"
                isAllCaps = false
                textSize = 11f
                setPadding(18, 4, 18, 4)
                minWidth = 0
                minimumWidth = 0
                setBackgroundColor(Color.parseColor("#64748B"))
                setTextColor(Color.WHITE)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    96
                )
                layoutParams = lp
                setOnClickListener {
                    val lastSlot = prefs.getActiveSlots().last()
                    prefs.activeSlotCount = prefs.activeSlotCount - 1
                    webBridge.removeSlotWebView(lastSlot)?.let { wv ->
                        frameWebViewPool.removeView(wv)
                        wv.destroy()
                    }
                    if (activeWebSlot == lastSlot) {
                        activeWebSlot = AiSlot.SLOT_1
                    }
                    tabWebViews.text = "Các AI (${prefs.activeSlotCount})"
                    selectWebSlot(activeWebSlot)
                    updateWorkModeUi()
                    toast("Đã giảm xuống ${prefs.activeSlotCount} AI để giải phóng RAM.")
                }
            }
            containerSlotButtons.addView(removeBtn)
        }
    }

    private fun setupProviderSpinner() {
        val names = PrefsManager.PROVIDER_PRESETS.map { it.name }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerProvider.adapter = adapter
        spinnerProvider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (ignoreProviderSpinner) return
                val preset = PrefsManager.PROVIDER_PRESETS[position]
                prefs.setUrlForSlot(activeWebSlot, preset.url)
                webBridge.loadUrl(activeWebSlot, preset.url)
                if (editingConfigSlot == activeWebSlot) {
                    etSlotUrl.setText(preset.url)
                }
                toast("Đã chuyển ${activeWebSlot.shortLabel} sang ${preset.name}")
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun setupRoleSpinners() {
        val labels = listOf("Tài khoản 1 (TK 1)", "Tài khoản 2 (TK 2)", "Tài khoản 3 (TK 3)")
        val adapter1 = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter1.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerManagerSlot.adapter = adapter1

        val adapter2 = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter2.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerCoderSlot.adapter = adapter2

        spinnerManagerSlot.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (ignoreRoleSpinners) return
                prefs.managerSlotIndex = position
                syncRoleSpinnersFromPrefs()
                updateWorkModeUi()
                renderSlotButtons()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        spinnerCoderSlot.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (ignoreRoleSpinners) return
                prefs.coderSlotIndex = position
                syncRoleSpinnersFromPrefs()
                updateWorkModeUi()
                renderSlotButtons()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun setupPerSlotConfigSpinners() {
        val slotLabels = AiSlot.entries.map { prefs.getRoleDisplayName(it) }
        val slotAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, slotLabels)
        slotAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerConfigSlot.adapter = slotAdapter

        val styleLabels = SlotWorkStyle.entries.map { it.labelVi }
        val styleAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, styleLabels)
        styleAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerSlotStyle.adapter = styleAdapter

        val modelLabels = PreferredGeminiModel.entries.map { it.labelVi }
        val modelAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, modelLabels)
        modelAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerSlotModel.adapter = modelAdapter

        val webModeLabels = PreferredWebMode.entries.map { it.labelVi }
        val webModeAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, webModeLabels)
        webModeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerSlotWebMode.adapter = webModeAdapter

        spinnerConfigSlot.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                editingConfigSlot = AiSlot.entries[position]
                loadPerSlotConfigIntoUi(editingConfigSlot)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun loadPerSlotConfigIntoUi(slot: AiSlot) {
        val cfg = prefs.getSlotConfig(slot)
        etSlotUrl.setText(cfg.url)
        spinnerSlotStyle.setSelection(SlotWorkStyle.entries.indexOf(cfg.workStyle).coerceAtLeast(0))
        spinnerSlotModel.setSelection(PreferredGeminiModel.entries.indexOf(cfg.geminiModel).coerceAtLeast(0))
        spinnerSlotWebMode.setSelection(PreferredWebMode.entries.indexOf(cfg.webMode).coerceAtLeast(0))
        etSlotCustomNote.setText(cfg.customNote)
    }

    private fun syncRoleSpinnersFromPrefs() {
        ignoreRoleSpinners = true
        spinnerManagerSlot.setSelection(prefs.managerSlotIndex)
        spinnerCoderSlot.setSelection(prefs.coderSlotIndex)
        spinnerManagerSlot.post { ignoreRoleSpinners = false }
    }

    private fun updateRoleSummaries() {
        val mgr = prefs.getManagerSlot().shortLabel
        val coder = prefs.getCoderSlot().shortLabel
        val specs = prefs.getSpecialistSlots()
        val specNames = specs.joinToString(", ") { it.shortLabel }
        val line = "$mgr = Tổng hợp  •  $coder = Chuyên Code  •  ${specs.size} Chuyên gia ($specNames)"
        tvRoleAssignmentSummary.text = line
        tvSettingsRolePreview.text = "Đội hình (${prefs.activeSlotCount} TK): $mgr tự quyết định gọi 0..${specs.size} Chuyên gia ($specNames) tùy độ khó từng vòng, tổng hợp giao $coder và lặp lại đến khi xong."
    }

    private fun updateWorkModeUi() {
        val isNew = prefs.workMode == WorkMode.NEW_PROJECT
        val activeBg = ContextCompat.getColor(this, R.color.primary)
        val idleBg = Color.parseColor("#E2E8F0")

        btnModeNew.backgroundTintList = ColorStateList.valueOf(if (isNew) activeBg else idleBg)
        btnModeNew.setTextColor(if (isNew) Color.WHITE else Color.parseColor("#334155"))

        btnModeContinue.backgroundTintList = ColorStateList.valueOf(if (!isNew) activeBg else idleBg)
        btnModeContinue.setTextColor(if (!isNew) Color.WHITE else Color.parseColor("#334155"))

        val mgr = prefs.getManagerSlot().shortLabel
        val coder = prefs.getCoderSlot().shortLabel
        if (isNew) {
            tvModeDescription.text =
                "• Tự mở New Chat sạch & áp chế độ mặc định trên cả ${prefs.activeSlotCount} tài khoản.\n" +
                    "• $mgr chia việc song song cho đội Chuyên gia → tổng hợp giao $coder → lặp đến khi xong."
        } else {
            tvModeDescription.text =
                "• Giữ nguyên link chat cũ đang mở trên TẤT CẢ các AI có sẵn (chỉ mở mới ở ô trống).\n" +
                    "• Tự hỏi $coder tóm tắt hiện trạng → $mgr điều phối đội Chuyên gia → tổng hợp giao $coder làm tiếp liền mạch."
        }
        val curVer = updateManager.getCurrentVersionName()
        findViewById<TextView>(R.id.tvVersionBadge).text = "v$curVer"
        tvCurrentAppVersion.text = "Phiên bản hiện tại: v$curVer"
        cbAutoUpdate.isChecked = prefs.autoUpdateEnabled
        updateRoleSummaries()
    }

    private fun loadGeneralSettingsIntoUi() {
        syncRoleSpinnersFromPrefs()
        syncMaxCyclesUi(prefs.maxCycles)
        cbRunFullCycles.isChecked = prefs.runFullCycles
        etStableSeconds.setText(prefs.stableSeconds.toString())
        updateRoleSummaries()
    }

    private fun syncMaxCyclesUi(value: Int) {
        val v = value.coerceIn(1, 20)
        prefs.maxCycles = v
        etStudioMaxCycles.setText(v.toString())
        etMaxCycles.setText(v.toString())
    }

    private fun bindClickListeners() {
        tabStudio.setOnClickListener { switchTab(0) }
        tabWebViews.setOnClickListener { switchTab(1) }
        tabLogs.setOnClickListener {
            renderSavedProjects()
            renderZipHistory()
            switchTab(2)
        }
        tabSettings.setOnClickListener { switchTab(3) }

        btnModeNew.setOnClickListener {
            prefs.workMode = WorkMode.NEW_PROJECT
            updateWorkModeUi()
        }
        btnModeContinue.setOnClickListener {
            prefs.workMode = WorkMode.CONTINUE_EXISTING
            updateWorkModeUi()
        }

        findViewById<Button>(R.id.btnClearSlotSession).setOnClickListener {
            webBridge.clearSessionForSlot(activeWebSlot, prefs.getUrlForSlot(activeWebSlot))
            toast("Đã xóa Cookie riêng của ${activeWebSlot.shortLabel}. Hãy đăng nhập tài khoản khác!")
        }
        findViewById<Button>(R.id.btnWebReload).setOnClickListener {
            webBridge.reload(activeWebSlot)
        }
        findViewById<Button>(R.id.btnCaptureNow).setOnClickListener {
            webBridge.captureLatestNow(activeWebSlot)
            toast("Đang thu phản hồi mới nhất từ ${activeWebSlot.shortLabel}")
        }

        btnCycleMinus.setOnClickListener {
            val cur = etStudioMaxCycles.text.toString().toIntOrNull() ?: prefs.maxCycles
            syncMaxCyclesUi(cur - 1)
        }
        btnCyclePlus.setOnClickListener {
            val cur = etStudioMaxCycles.text.toString().toIntOrNull() ?: prefs.maxCycles
            syncMaxCyclesUi(cur + 1)
        }
        cbRunFullCycles.setOnCheckedChangeListener { _, isChecked ->
            prefs.runFullCycles = isChecked
        }

        btnStartAuto.setOnClickListener { startAutonomousRun() }
        btnStopAuto.setOnClickListener { stopAutonomousRun() }

        findViewById<Button>(R.id.btnCopyLogs).setOnClickListener { copyDiagnosticLogsToClipboard() }
        findViewById<Button>(R.id.btnExportReport).setOnClickListener { exportAndShareReport() }
        findViewById<Button>(R.id.btnClearLogs).setOnClickListener {
            logBuilder.clear()
            tvLogConsole.text = "Đã xóa nhật ký."
        }

        findViewById<Button>(R.id.btnSaveGeneralSettings).setOnClickListener {
            syncMaxCyclesUi(etMaxCycles.text.toString().toIntOrNull() ?: 5)
            prefs.stableSeconds = etStableSeconds.text.toString().toIntOrNull() ?: 5
            updateWorkModeUi()
            renderSlotButtons()
            toast("Đã lưu cấu hình chung của đội hình!")
        }

        findViewById<Button>(R.id.btnSaveSlotConfig).setOnClickListener {
            val oldUrl = prefs.getUrlForSlot(editingConfigSlot)
            val newCfg = SlotProfileConfig(
                url = etSlotUrl.text.toString().trim().ifEmpty { oldUrl },
                workStyle = SlotWorkStyle.entries[spinnerSlotStyle.selectedItemPosition],
                geminiModel = PreferredGeminiModel.entries[spinnerSlotModel.selectedItemPosition],
                webMode = PreferredWebMode.entries[spinnerSlotWebMode.selectedItemPosition],
                customNote = etSlotCustomNote.text.toString()
            )
            prefs.saveSlotConfig(editingConfigSlot, newCfg)
            if (newCfg.url != oldUrl) {
                webBridge.loadUrl(editingConfigSlot, newCfg.url)
            } else {
                webBridge.applyPreferredModelAndMode(editingConfigSlot, newCfg.geminiModel, newCfg.webMode)
            }
            toast("Đã lưu & áp dụng cho ${editingConfigSlot.shortLabel}: ${newCfg.geminiModel.labelVi} / ${newCfg.webMode.labelVi}")
        }

        cbAutoUpdate.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoUpdateEnabled = isChecked
        }

        findViewById<Button>(R.id.btnBatteryExempt).setOnClickListener {
            requestIgnoreBatteryOptimization()
        }

        btnCheckUpdateNow.setOnClickListener {
            checkAndDownloadUpdate(isManual = true)
        }
    }

    private fun scheduleSilentUpdateCheck() {
        if (!prefs.autoUpdateEnabled) return
        lifecycleScope.launch {
            delay(3000L)
            checkAndDownloadUpdate(isManual = false)
        }
    }

    private fun checkAndDownloadUpdate(isManual: Boolean) {
        lifecycleScope.launch {
            if (isManual) {
                btnCheckUpdateNow.isEnabled = false
                tvUpdateStatus.text = "Đang kiểm tra bản mới..."
            }
            val release = updateManager.checkLatestRelease()
            if (release == null) {
                if (isManual) {
                    tvUpdateStatus.text = "Bạn đang dùng phiên bản mới nhất (v${updateManager.getCurrentVersionName()})."
                    toast("App đã ở phiên bản mới nhất!")
                    btnCheckUpdateNow.isEnabled = true
                }
                return@launch
            }

            tvUpdateStatus.text = "Tìm thấy bản v${release.versionName}! Đang tải ngầm..."
            if (isManual) {
                toast("Đang tải bản cập nhật v${release.versionName}...")
            }
            val apkFile = updateManager.downloadApk(release) { pct ->
                runOnUiThread {
                    tvUpdateStatus.text = "Đang tải bản v${release.versionName}: $pct%"
                }
            }
            if (isManual) btnCheckUpdateNow.isEnabled = true

            if (apkFile == null) {
                tvUpdateStatus.text = "Không tải được bản v${release.versionName}. Vui lòng thử lại sau."
                if (isManual) toast("Tải bản cập nhật thất bại, hãy kiểm tra mạng.")
                return@launch
            }

            tvUpdateStatus.text = "Đã tải sẵn bản v${release.versionName}. Chạm để cài đặt."
            OrchestratorForegroundService.pushAlert(this@MainActivity, "Gemini Flow có bản mới v${release.versionName}", "Đã tải sẵn file cài đặt. Chạm để mở app và bấm Cập nhật ngay.")
            promptInstallUpdate(release.versionName, release.releaseNotes, apkFile)
        }
    }

    private fun promptInstallUpdate(versionName: String, notes: String, apkFile: File) {
        if (isFinishing || isDestroyed) return
        val msg = buildString {
            append("Bản mới v$versionName đã được tải sẵn về máy.")
            if (notes.isNotBlank()) {
                append("\n\nNội dung cập nhật:\n")
                append(notes.take(400))
            }
            append("\n\nBấm Cập nhật để cài đè giữ nguyên toàn bộ tài khoản và dữ liệu.")
        }
        AlertDialog.Builder(this)
            .setTitle("Có bản cập nhật v$versionName")
            .setMessage(msg)
            .setPositiveButton("Cập nhật ngay") { _, _ ->
                if (!updateManager.canInstallPackages()) {
                    toast("Hãy bật 'Cho phép từ nguồn này' rồi bấm Cập nhật lại.")
                    updateManager.openInstallPermissionSettings()
                } else {
                    val launched = updateManager.launchApkInstaller(apkFile)
                    if (!launched) {
                        toast("Không mở được trình cài đặt APK.")
                    }
                }
            }
            .setNegativeButton("Để sau", null)
            .show()
    }

    private fun switchTab(index: Int) {
        panelStudio.visibility = if (index == 0) View.VISIBLE else View.GONE
        panelWebViews.visibility = if (index == 1) View.VISIBLE else View.INVISIBLE
        panelLogs.visibility = if (index == 2) View.VISIBLE else View.GONE
        panelSettings.visibility = if (index == 3) View.VISIBLE else View.GONE

        when (index) {
            0 -> panelStudio.bringToFront()
            1 -> panelWebViews.bringToFront()
            2 -> panelLogs.bringToFront()
            3 -> panelSettings.bringToFront()
        }

        val primaryColor = ContextCompat.getColor(this, R.color.primary)
        val mutedColor = ContextCompat.getColor(this, R.color.text_secondary)
        val tabs = listOf(tabStudio, tabWebViews, tabLogs, tabSettings)
        tabs.forEachIndexed { idx, btn ->
            btn.setTextColor(if (idx == index) primaryColor else mutedColor)
            btn.setTypeface(null, if (idx == index) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun selectWebSlot(slot: AiSlot) {
        activeWebSlot = slot
        for (s in prefs.getActiveSlots()) {
            webBridge.getWebView(s)?.visibility = if (s == slot) View.VISIBLE else View.INVISIBLE
        }
        renderSlotButtons()

        val currentUrl = prefs.getUrlForSlot(slot)
        val presetIdx = PrefsManager.PROVIDER_PRESETS.indexOfFirst { it.url == currentUrl }
        if (presetIdx >= 0) {
            ignoreProviderSpinner = true
            spinnerProvider.setSelection(presetIdx)
            spinnerProvider.post { ignoreProviderSpinner = false }
        }
    }

    private fun startAutonomousRun() {
        val goal = etMasterGoal.text.toString().trim()
        if (goal.isEmpty()) {
            toast("Hãy nhập yêu cầu tổng trước khi chạy.")
            return
        }
        btnStartAuto.isEnabled = false
        btnStopAuto.isEnabled = true
        tvRoadmapPreview.visibility = View.GONE
        tvRoadmapPreview.text = ""
        containerCycleCards.removeAllViews()

        val mode = prefs.workMode
        OrchestratorForegroundService.startOrUpdate(
            this,
            "Đang chạy vòng lặp Đa-AI (${prefs.getManagerSlot().shortLabel} → Chuyên gia → ${prefs.getCoderSlot().shortLabel})..."
        )

        val chosenCycles = etStudioMaxCycles.text.toString().toIntOrNull() ?: prefs.maxCycles
        syncMaxCyclesUi(chosenCycles)
        prefs.runFullCycles = cbRunFullCycles.isChecked
        val rules = etProjectRules.text.toString().trim()
        prefs.lastProjectRules = rules
        pipelineJob = lifecycleScope.launch {
            engine.runHubAndSpokeLoop(mode = mode, masterGoal = goal, projectRules = rules)
            btnStartAuto.isEnabled = true
            btnStopAuto.isEnabled = false
            OrchestratorForegroundService.stop(this@MainActivity)
        }
    }

    private fun stopAutonomousRun() {
        engine.stop()
        pipelineJob?.cancel()
        btnStartAuto.isEnabled = true
        btnStopAuto.isEnabled = false
        OrchestratorForegroundService.stop(this)
        tvPhaseBadge.text = "ĐÃ DỪNG"
        tvLiveStepDetail.text = "Đã dừng vòng lặp điều phối theo yêu cầu."
        onLog("--- ĐÃ DỪNG VÒNG LẶP ---")
    }

    private fun renderSavedProjects() {
        containerSavedProjects.removeAllViews()
        val list = projectStore.getAll()
        if (list.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "Chưa có dự án nào được lưu. Tiến trình sẽ tự động lưu lại ngay khi bạn bấm chạy."
                textSize = 12f
                setTextColor(Color.parseColor("#64748B"))
            }
            containerSavedProjects.addView(emptyTv)
            return
        }

        for (p in list) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#F8FAFC"))
                setPadding(18, 12, 18, 12)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = 10
                layoutParams = lp
                setOnClickListener {
                    val detailMsg = buildString {
                        append("Yêu cầu: ${p.masterGoal.take(300)}\n\n")
                        append("Link chat AI đã lưu: ${p.slotChatUrls.size} tài khoản\n")
                        if (p.roadmapLines.isNotEmpty()) {
                            append("\n--- LỘ TRÌNH GIAI ĐOẠN ---\n")
                            for (rm in p.roadmapLines) append(rm).append("\n")
                        }
                        if (p.roundSummaries.isNotEmpty()) {
                            append("\n--- NHẬT KÝ SỬA CHỮA TỪNG VÒNG ---\n")
                            for (rs in p.roundSummaries) {
                                append("• ").append(rs).append("\n\n")
                            }
                        } else if (p.latestSummary.isNotBlank()) {
                            append("\nTóm tắt gần nhất:\n").append(p.latestSummary)
                        }
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("${p.title} (${p.cyclesCompleted} vòng)")
                        .setMessage(detailMsg)
                        .setPositiveButton("Tiếp tục & Mở lại link AI") { _, _ ->
                            etMasterGoal.setText(p.masterGoal)
                            if (p.projectRules.isNotBlank()) etProjectRules.setText(p.projectRules)
                            prefs.workMode = WorkMode.CONTINUE_EXISTING
                            var restoredCount = 0
                            for ((slotName, savedUrl) in p.slotChatUrls) {
                                val slot = AiSlot.entries.firstOrNull { it.name == slotName }
                                if (slot != null && savedUrl.startsWith("http")) {
                                    webBridge.loadUrl(slot, savedUrl)
                                    restoredCount++
                                }
                            }
                            updateWorkModeUi()
                            switchTab(0)
                            toast("Đã nạp dự án & khôi phục $restoredCount link chat AI!")
                        }
                        .setNeutralButton("Xóa") { _, _ ->
                            projectStore.deleteById(p.id)
                            renderSavedProjects()
                        }
                        .setNegativeButton("Đóng", null)
                        .show()
                }
            }
            val tvTop = TextView(this).apply {
                text = "${p.title}  •  [${p.status}]"
                textSize = 12f
                setTextColor(Color.parseColor("#0F172A"))
            }
            val tvSub = TextView(this).apply {
                text = "${p.modeName} • ${p.cyclesCompleted} vòng • ${p.slotChatUrls.size} link AI • ${p.updatedAt} (chạm xem/tiếp tục)"
                textSize = 11f
                setTextColor(Color.parseColor("#4F46E5"))
            }
            row.addView(tvTop)
            row.addView(tvSub)
            containerSavedProjects.addView(row)
        }
    }

    private fun renderZipHistory() {
        containerZipHistory.removeAllViews()
        val files = webBridge.listSessionZipFiles()
        if (files.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "Chưa có file ZIP/Diff nào được thu tự động."
                textSize = 11f
                setTextColor(Color.parseColor("#64748B"))
            }
            containerZipHistory.addView(emptyTv)
            return
        }
        val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())
        for (f in files) {
            val tv = TextView(this).apply {
                val kb = (f.length() / 1024).coerceAtLeast(1)
                text = "${f.name}  (${kb} KB • ${fmt.format(Date(f.lastModified()))})"
                textSize = 11f
                setPadding(12, 10, 12, 10)
                setBackgroundColor(Color.parseColor("#F1F5F9"))
                setTextColor(Color.parseColor("#0F172A"))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = 6
                layoutParams = lp
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(f.name)
                        .setMessage("Chọn thao tác cho file này (${kb} KB):")
                        .setPositiveButton("Lưu ra Download") { _, _ -> saveFileToDownloads(f) }
                        .setNeutralButton("Chia sẻ") { _, _ -> shareSessionFile(f) }
                        .setNegativeButton("Quay lại bản này") { _, _ ->
                            webBridge.setRollbackFile(f)
                            prefs.workMode = WorkMode.CONTINUE_EXISTING
                            updateWorkModeUi()
                            switchTab(0)
                            toast("Đã chọn '${f.name}' làm bản gốc cho vòng tiếp theo!")
                        }
                        .show()
                }
            }
            containerZipHistory.addView(tv)
        }
    }

    private fun shareSessionFile(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val mime = if (file.name.endsWith(".zip", ignoreCase = true)) "application/zip" else "text/plain"
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Chia sẻ ${file.name}"))
        } catch (e: Exception) {
            toast("Không chia sẻ được file: ${e.message}")
        }
    }

    private fun saveFileToDownloads(file: File) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                        put(
                            MediaStore.Downloads.MIME_TYPE,
                            if (file.name.endsWith(".zip", ignoreCase = true)) "application/zip" else "text/plain"
                        )
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { out ->
                            file.inputStream().use { it.copyTo(out) }
                        }
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    if (!dlDir.exists()) dlDir.mkdirs()
                    file.copyTo(File(dlDir, file.name), overwrite = true)
                }
                withContext(Dispatchers.Main) {
                    toast("Đã lưu '${file.name}' vào thư mục Download!")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    toast("Lỗi lưu Download: ${e.message}")
                }
            }
        }
    }

    private suspend fun buildDiagnosticLogText(): String {
        val activeSlots = prefs.getActiveSlots()
        val liveUrls = webBridge.getCurrentUrlsMap(activeSlots)
        val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        return buildString {
            append("=== GEMINI FLOW - DNT DIAGNOSTIC LOG (v${updateManager.getCurrentVersionName()}) ===\n")
            append("Thời gian: $nowStr\n")
            append("Chế độ: ${if (prefs.workMode == WorkMode.NEW_PROJECT) "Dự án MỚI" else "Dự án CÓ SẴN"}\n")
            append("Số vòng: ${prefs.maxCycles} | Chạy đủ vòng: ${if (prefs.runFullCycles) "BẬT" else "TẮT"}\n")
            append("Đội hình (${activeSlots.size} TK): Manager=${prefs.getManagerSlot().shortLabel}, Coder=${prefs.getCoderSlot().shortLabel}, Chuyên gia=${prefs.getSpecialistSlots().joinToString(",") { it.shortLabel }}\n")
            append("Multi-Profile WebView: ${if (webBridge.isMultiProfileSupported()) "BẬT" else "KHÔNG HỖ TRỢ"}\n")
            append("--- TRẠNG THÁI TỪNG AI ---\n")
            for (s in activeSlots) {
                val cfg = prefs.getSlotConfig(s)
                val curUrl = liveUrls[s.name] ?: cfg.url
                append("- ${s.shortLabel}: Model=${cfg.geminiModel.labelVi} | Mode=${cfg.webMode.labelVi} | URL=$curUrl\n")
            }
            append("\n--- NHẬT KÝ HỆ THỐNG ---\n")
            append(logBuilder.toString().ifBlank { "(Chưa có nhật ký chạy)" })
        }
    }

    private fun copyDiagnosticLogsToClipboard() {
        lifecycleScope.launch {
            val diag = buildDiagnosticLogText()
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Gemini Flow Diagnostic Log", diag))
            toast("Đã chép toàn bộ Log chẩn đoán! Dán trực tiếp để gửi kiểm tra.")
        }
    }

    private fun exportAndShareReport() {
        lifecycleScope.launch {
            try {
                val diag = buildDiagnosticLogText()
                val report = engine.getLastReport()
                val combined = buildString {
                    if (report.isNotBlank()) {
                        append(report).append("\n\n---\n\n")
                    }
                    append("## Nhật ký chẩn đoán kỹ thuật\n\n```text\n")
                    append(diag)
                    append("\n```\n")
                }
                val outFile = withContext(Dispatchers.IO) {
                    val root = getExternalFilesDir(null) ?: cacheDir
                    val dir = File(root, "exports")
                    if (!dir.exists()) dir.mkdirs()
                    val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val f = File(dir, "Gemini_Flow_Report_${ts}.md")
                    f.writeText(combined, StandardCharsets.UTF_8)
                    f
                }
                val uri = FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", outFile)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/markdown"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "Chia sẻ báo cáo & Log Đa-AI"))
            } catch (e: Exception) {
                toast("Lỗi xuất báo cáo: ${e.message}")
            }
        }
    }

    // ==================== ENGINE LISTENER ====================

    override fun onPhaseChanged(phaseLabel: String, progress: Int, detail: String) {
        runOnUiThread {
            tvPhaseBadge.text = phaseLabel
            progressPipeline.progress = progress
            tvLiveStepDetail.text = detail
            tvHeaderStatus.text = "$phaseLabel • $progress%"
            OrchestratorForegroundService.startOrUpdate(this, "$phaseLabel: $detail", progress)
        }
    }

    override fun onLog(line: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        runOnUiThread {
            logBuilder.append("[").append(time).append("] ").append(line).append("\n")
            tvLogConsole.text = logBuilder.toString()
            scrollLogs.post { scrollLogs.fullScroll(View.FOCUS_DOWN) }
        }
    }

    override fun onRoadmapUpdated(blueprintSummary: String, stages: List<RoadmapStage>) {
        runOnUiThread {
            if (stages.isEmpty()) {
                tvRoadmapPreview.visibility = View.GONE
                return@runOnUiThread
            }
            val doneCount = stages.count { it.completed }
            val text = buildString {
                append("LỘ TRÌNH TỰ ĐỘNG ($doneCount/${stages.size} giai đoạn)\n")
                for (st in stages) {
                    val mark = if (st.completed) "✅" else "⬜"
                    append("$mark GĐ ${st.stageNumber} [${st.phase}]: ${st.title}\n")
                }
            }.trim()
            tvRoadmapPreview.text = text
            tvRoadmapPreview.visibility = View.VISIBLE
        }
    }

    override fun onCyclesUpdated(cycles: List<LoopCycleCard>) {
        runOnUiThread {
            containerCycleCards.removeAllViews()
            for (c in cycles) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(22, 16, 22, 16)
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.bottomMargin = 12
                    layoutParams = lp
                }
                val tvTitle = TextView(this).apply {
                    text = "Vòng ${c.cycleNumber}: ${c.goal}  [${c.stage.labelVi}]"
                    textSize = 13f
                    setTextColor(
                        when (c.stage) {
                            CycleStage.COMPLETED -> Color.parseColor("#059669")
                            CycleStage.STOPPED -> Color.parseColor("#DC2626")
                            else -> Color.parseColor("#4F46E5")
                        }
                    )
                }
                card.addView(tvTitle)
                if (c.specialistRoles.isNotEmpty()) {
                    val tvSpecs = TextView(this).apply {
                        text = "Phân mảng: " + c.specialistRoles.joinToString("  |  ")
                        textSize = 11f
                        setTextColor(Color.parseColor("#475569"))
                    }
                    card.addView(tvSpecs)
                }
                if (c.attachedFileName.isNotBlank()) {
                    val tvFile = TextView(this).apply {
                        text = "File phân tích: ${c.attachedFileName}"
                        textSize = 11f
                        setTextColor(Color.parseColor("#0284C7"))
                    }
                    card.addView(tvFile)
                }
                if (c.humanReport.isNotBlank()) {
                    val tvReport = TextView(this).apply {
                        text = c.humanReport
                        textSize = 12f
                        setPadding(0, 6, 0, 0)
                        setTextColor(Color.parseColor("#0F172A"))
                    }
                    card.addView(tvReport)
                }
                containerCycleCards.addView(card)
            }
        }
    }

    override fun onRoundCompleted(cycle: Int, maxCycles: Int, humanSummary: String) {
        runOnUiThread {
            OrchestratorForegroundService.pushRoundNotification(this, cycle, maxCycles, humanSummary)
        }
    }

    override fun onProjectsUpdated() {
        runOnUiThread {
            renderSavedProjects()
            renderZipHistory()
        }
    }

    override fun onCompleted(finalReport: String, totalCycles: Int) {
        runOnUiThread {
            renderSavedProjects()
            OrchestratorForegroundService.pushAlert(
                this,
                "Gemini Flow — Hoàn tất!",
                "Đội Đa-AI đã hoàn thành sau $totalCycles vòng. Chạm để xem báo cáo chi tiết."
            )
            toast("Hoàn tất vòng lặp Đa-AI sau $totalCycles vòng!")
        }
    }

    override fun onError(message: String) {
        runOnUiThread {
            tvPhaseBadge.text = "LỖI"
            tvLiveStepDetail.text = message
            onLog("LỖI: $message")
            OrchestratorForegroundService.pushAlert(this, "Gemini Flow — Cần chú ý", "Vòng lặp gặp sự cố: $message")
            toast(message)
        }
    }

    private fun requestIgnoreBatteryOptimization() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                toast("App đã được cấp quyền chạy nền xuyên suốt khi khóa màn hình!")
                return
            }
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {
                    toast("Hãy vào Cài đặt pin -> Gemini Flow - DNT -> Không hạn chế.")
                }
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        engine.stop()
        OrchestratorForegroundService.stop(this)
        super.onDestroy()
    }
}
