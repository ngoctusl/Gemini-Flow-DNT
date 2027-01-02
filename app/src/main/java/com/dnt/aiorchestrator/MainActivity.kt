package com.dnt.aiorchestrator

import android.Manifest
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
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
import android.widget.HorizontalScrollView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import com.dnt.aiorchestrator.engine.InputFileProcessor
import com.dnt.aiorchestrator.engine.OrchestratorEngine
import com.dnt.aiorchestrator.engine.ProcessedInputFile
import com.dnt.aiorchestrator.model.AiSlot
import com.dnt.aiorchestrator.model.CycleStage
import com.dnt.aiorchestrator.model.LoopCycleCard
import com.dnt.aiorchestrator.model.PreferredGeminiModel
import com.dnt.aiorchestrator.model.PreferredWebMode
import com.dnt.aiorchestrator.model.RoadmapStage
import com.dnt.aiorchestrator.model.SlotProfileConfig
import com.dnt.aiorchestrator.model.SlotRuntimeState
import com.dnt.aiorchestrator.model.SlotWorkStyle
import com.dnt.aiorchestrator.model.WorkMode
import com.dnt.aiorchestrator.service.OrchestratorForegroundService
import com.dnt.aiorchestrator.storage.FlightRecorder
import com.dnt.aiorchestrator.storage.LogFilter
import com.dnt.aiorchestrator.storage.LogSeverity
import com.dnt.aiorchestrator.storage.PrefsManager
import com.dnt.aiorchestrator.storage.ProjectStore
import com.dnt.aiorchestrator.updater.AppUpdateManager
import com.dnt.aiorchestrator.web.AiWebBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
    private lateinit var flightRecorder: FlightRecorder

    private var activeWebSlot: AiSlot = AiSlot.SLOT_1
    private var editingConfigSlot: AiSlot = AiSlot.SLOT_1
    private var activeArchiveSubTab: Int = 0
    private var activeLogFilter: LogFilter = LogFilter.ALL
    private var advancedExpanded: Boolean = false
    private val uiHandler = Handler(Looper.getMainLooper())
    private var logRefreshScheduled: Boolean = false
    private var pipelineJob: Job? = null
    private var etaTickerJob: Job? = null
    private var runStartMs: Long = 0L
    private var lastRoundFinishMs: Long = 0L
    private var completedRoundsThisRun: Int = 0
    private val roundDurationsMs = ArrayList<Long>()
    private var currentPhaseTitle: String = ""
    private var currentPhaseProgress: Int = 0
    private var isPipelineRunning: Boolean = false
    private var resumeStartCycleOffset: Int = 0
    private val slotRuntimeStates = LinkedHashMap<AiSlot, SlotRuntimeState>()
    private val attachedInputs = ArrayList<ProcessedInputFile>()

    private val pickFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) handlePickedAttachment(uri)
    }

    private val pickImageLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) handlePickedAttachment(uri)
    }

    // Panels & Bottom Tabs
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
    private lateinit var tvVersionBadge: TextView
    private lateinit var btnModeNew: Button
    private lateinit var btnModeContinue: Button
    private lateinit var tvModeDescription: TextView
    private lateinit var tvRoleAssignmentSummary: TextView
    private lateinit var etMasterGoal: EditText
    private lateinit var btnAttachFile: Button
    private lateinit var btnAttachImage: Button
    private lateinit var scrollAttachedChips: HorizontalScrollView
    private lateinit var containerAttachedChips: LinearLayout
    private lateinit var etProjectRules: EditText
    private lateinit var tvToggleAdvanced: TextView
    private lateinit var layoutAdvancedOptions: LinearLayout
    private lateinit var btnCycleMinus: Button
    private lateinit var etStudioMaxCycles: EditText
    private lateinit var btnCyclePlus: Button
    private lateinit var tvCycleEtaEstimate: TextView
    private lateinit var btnPresetKotlin: Button
    private lateinit var btnPresetFlutter: Button
    private lateinit var btnPresetChromeExt: Button
    private lateinit var cbRunFullCycles: CheckBox
    private lateinit var cbAutoExportDownload: CheckBox
    private lateinit var btnStartAuto: Button
    private lateinit var btnPauseResumeLive: Button
    private lateinit var btnAddRoundsLive: Button
    private lateinit var btnStopAuto: Button
    private lateinit var tvPhaseBadge: TextView
    private lateinit var progressPipeline: ProgressBar
    private lateinit var tvLiveEtaBar: TextView
    private lateinit var tvLiveStepDetail: TextView
    private lateinit var containerLiveAiGrid: LinearLayout
    private lateinit var tvRoadmapPreview: TextView
    private lateinit var containerCycleCards: LinearLayout

    // WebViews Hub
    private lateinit var containerSlotButtons: LinearLayout
    private lateinit var btnAddAiQuick: Button
    private lateinit var btnRemoveAiQuick: Button
    private lateinit var frameWebViewPool: FrameLayout
    private lateinit var spinnerProvider: Spinner

    // Archive & Logs Sub-Tabs
    private lateinit var btnSubTabProjects: Button
    private lateinit var btnSubTabFiles: Button
    private lateinit var btnSubTabLogs: Button
    private lateinit var subPanelProjects: ScrollView
    private lateinit var subPanelFiles: ScrollView
    private lateinit var subPanelLogs: LinearLayout
    private lateinit var containerSavedProjects: LinearLayout
    private lateinit var containerZipHistory: LinearLayout
    private lateinit var btnLogFilterAll: Button
    private lateinit var btnLogFilterJourney: Button
    private lateinit var btnLogFilterZip: Button
    private lateinit var btnLogFilterErrors: Button
    private lateinit var tvLogStats: TextView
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = PrefsManager(this)
        projectStore = ProjectStore(this)
        flightRecorder = FlightRecorder(this)
        flightRecorder.loadPersistedLogs()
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
        renderLiveAiGrid()
        renderSavedProjects()
        renderZipHistory()
        switchArchiveSubTab(0)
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
        tvVersionBadge = findViewById(R.id.tvVersionBadge)
        btnModeNew = findViewById(R.id.btnModeNew)
        btnModeContinue = findViewById(R.id.btnModeContinue)
        tvModeDescription = findViewById(R.id.tvModeDescription)
        tvRoleAssignmentSummary = findViewById(R.id.tvRoleAssignmentSummary)
        etMasterGoal = findViewById(R.id.etMasterGoal)
        btnAttachFile = findViewById(R.id.btnAttachFile)
        btnAttachImage = findViewById(R.id.btnAttachImage)
        scrollAttachedChips = findViewById(R.id.scrollAttachedChips)
        containerAttachedChips = findViewById(R.id.containerAttachedChips)
        etProjectRules = findViewById(R.id.etProjectRules)
        tvToggleAdvanced = findViewById(R.id.tvToggleAdvanced)
        layoutAdvancedOptions = findViewById(R.id.layoutAdvancedOptions)
        btnCycleMinus = findViewById(R.id.btnCycleMinus)
        etStudioMaxCycles = findViewById(R.id.etStudioMaxCycles)
        btnCyclePlus = findViewById(R.id.btnCyclePlus)
        tvCycleEtaEstimate = findViewById(R.id.tvCycleEtaEstimate)
        btnPresetKotlin = findViewById(R.id.btnPresetKotlin)
        btnPresetFlutter = findViewById(R.id.btnPresetFlutter)
        btnPresetChromeExt = findViewById(R.id.btnPresetChromeExt)
        cbRunFullCycles = findViewById(R.id.cbRunFullCycles)
        cbAutoExportDownload = findViewById(R.id.cbAutoExportDownload)

        etProjectRules.setText(prefs.lastProjectRules)
        if (prefs.lastProjectRules.isNotBlank()) {
            setAdvancedDrawerExpanded(true)
        }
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
        btnPauseResumeLive = findViewById(R.id.btnPauseResumeLive)
        btnAddRoundsLive = findViewById(R.id.btnAddRoundsLive)
        btnStopAuto = findViewById(R.id.btnStopAuto)
        tvPhaseBadge = findViewById(R.id.tvPhaseBadge)
        progressPipeline = findViewById(R.id.progressPipeline)
        tvLiveEtaBar = findViewById(R.id.tvLiveEtaBar)
        tvLiveStepDetail = findViewById(R.id.tvLiveStepDetail)
        containerLiveAiGrid = findViewById(R.id.containerLiveAiGrid)
        tvRoadmapPreview = findViewById(R.id.tvRoadmapPreview)
        containerCycleCards = findViewById(R.id.containerCycleCards)

        containerSlotButtons = findViewById(R.id.containerSlotButtons)
        btnAddAiQuick = findViewById(R.id.btnAddAiQuick)
        btnRemoveAiQuick = findViewById(R.id.btnRemoveAiQuick)
        frameWebViewPool = findViewById(R.id.frameWebViewPool)
        spinnerProvider = findViewById(R.id.spinnerProvider)

        btnSubTabProjects = findViewById(R.id.btnSubTabProjects)
        btnSubTabFiles = findViewById(R.id.btnSubTabFiles)
        btnSubTabLogs = findViewById(R.id.btnSubTabLogs)
        subPanelProjects = findViewById(R.id.subPanelProjects)
        subPanelFiles = findViewById(R.id.subPanelFiles)
        subPanelLogs = findViewById(R.id.subPanelLogs)
        containerSavedProjects = findViewById(R.id.containerSavedProjects)
        containerZipHistory = findViewById(R.id.containerZipHistory)
        btnLogFilterAll = findViewById(R.id.btnLogFilterAll)
        btnLogFilterJourney = findViewById(R.id.btnLogFilterJourney)
        btnLogFilterZip = findViewById(R.id.btnLogFilterZip)
        btnLogFilterErrors = findViewById(R.id.btnLogFilterErrors)
        tvLogStats = findViewById(R.id.tvLogStats)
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

    private fun handlePickedAttachment(uri: Uri) {
        toast("Đang xử lý tệp đính kèm...")
        lifecycleScope.launch {
            val processed = InputFileProcessor.importFromUri(this@MainActivity, uri, webBridge.getSessionFilesDir())
            if (processed == null) {
                toast("Không đọc được tệp này. Hãy thử chọn tệp khác.")
                return@launch
            }
            attachedInputs.removeAll { it.storedFile.name == processed.storedFile.name }
            attachedInputs.add(processed)
            renderAttachedInputChips()
            renderZipHistory()
            if (processed.kind == "HAR") {
                toast("Đã lọc sạch Cookie/Token từ file HAR & rút gọn API!")
            } else {
                toast("Đã đính kèm: ${processed.displayName}")
            }
        }
    }

    private fun renderAttachedInputChips() {
        containerAttachedChips.removeAllViews()
        if (attachedInputs.isEmpty()) {
            scrollAttachedChips.visibility = View.GONE
            return
        }
        scrollAttachedChips.visibility = View.VISIBLE
        for (item in attachedInputs) {
            val (bgColor, fgColor, strokeColor) = when (item.kind) {
                "HAR" -> Triple(Color.parseColor("#F3E8FF"), Color.parseColor("#6D28D9"), Color.parseColor("#DDD6FE"))
                "IMAGE" -> Triple(Color.parseColor("#ECFDF5"), Color.parseColor("#047857"), Color.parseColor("#A7F3D0"))
                else -> Triple(Color.parseColor("#EEF2FF"), Color.parseColor("#3730A3"), Color.parseColor("#C7D2FE"))
            }
            val chip = TextView(this).apply {
                text = "${item.chipLabel}   ✕"
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(fgColor)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = makePillDrawable(fillColor = bgColor, strokeColor = strokeColor, radiusDp = 14)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.marginEnd = dp(6)
                layoutParams = lp
                setOnClickListener {
                    attachedInputs.remove(item)
                    renderAttachedInputChips()
                    toast("Đã gỡ đính kèm: ${item.displayName}")
                }
            }
            containerAttachedChips.addView(chip)
        }
    }

    private fun setAdvancedDrawerExpanded(expanded: Boolean) {
        advancedExpanded = expanded
        layoutAdvancedOptions.visibility = if (expanded) View.VISIBLE else View.GONE
        tvToggleAdvanced.text = if (expanded) "⚙ Tùy chọn ▴" else "⚙ Tùy chọn ▾"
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
                wv.visibility = View.VISIBLE
                val isActive = (slot == activeWebSlot)
                wv.alpha = if (isActive) 1f else 0.01f
                wv.translationZ = if (isActive) 10f else 0f
                wv.isClickable = isActive
                wv.isFocusable = isActive
                wv.isFocusableInTouchMode = isActive
                frameWebViewPool.addView(wv)
            }
        }
        tabWebViews.text = "🤖\nCác AI (${slots.size})"
    }

    private fun makePillDrawable(fillColor: Int, strokeColor: Int = Color.TRANSPARENT, radiusDp: Int = 16): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            if (strokeColor != Color.TRANSPARENT) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    private fun renderSlotButtons() {
        containerSlotButtons.removeAllViews()
        val slots = prefs.getActiveSlots()
        val activeBg = ContextCompat.getColor(this, R.color.primary)
        val idleBg = Color.parseColor("#1E293B")
        val activeStroke = Color.parseColor("#818CF8")
        val idleStroke = Color.parseColor("#334155")

        for (slot in slots) {
            val isSelected = slot == activeWebSlot
            val pill = TextView(this).apply {
                text = prefs.getRoleDisplayName(slot)
                textSize = 11f
                gravity = Gravity.CENTER
                setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = makePillDrawable(
                    fillColor = if (isSelected) activeBg else idleBg,
                    strokeColor = if (isSelected) activeStroke else idleStroke,
                    radiusDp = 16
                )
                setTextColor(if (isSelected) Color.WHITE else Color.parseColor("#CBD5E1"))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(32)
                )
                lp.marginEnd = dp(6)
                layoutParams = lp
                setOnClickListener { selectWebSlot(slot) }
            }
            containerSlotButtons.addView(pill)
        }

        btnAddAiQuick.isEnabled = prefs.activeSlotCount < AiSlot.entries.size
        btnAddAiQuick.alpha = if (btnAddAiQuick.isEnabled) 1f else 0.4f
        btnRemoveAiQuick.isEnabled = prefs.activeSlotCount > 3
        btnRemoveAiQuick.alpha = if (btnRemoveAiQuick.isEnabled) 1f else 0.4f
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
        val labels = listOf("TK 1", "TK 2", "TK 3")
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
                refreshConfigSlotSpinnerLabels()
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
                refreshConfigSlotSpinnerLabels()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun setupPerSlotConfigSpinners() {
        refreshConfigSlotSpinnerLabels()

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

    private fun refreshConfigSlotSpinnerLabels() {
        val currentIdx = editingConfigSlot.index.coerceIn(0, AiSlot.entries.lastIndex)
        val slotLabels = AiSlot.entries.map { prefs.getRoleDisplayName(it) }
        val slotAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, slotLabels)
        slotAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerConfigSlot.adapter = slotAdapter
        spinnerConfigSlot.setSelection(currentIdx)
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
        tvRoleAssignmentSummary.text = "Đội hình ${prefs.activeSlotCount} AI: $mgr Tổng hợp • $coder Code • ${specs.size} Chuyên gia  ›"
        tvSettingsRolePreview.text = "Đội hình (${prefs.activeSlotCount} TK): $mgr điều phối 0..${specs.size} Chuyên gia ($specNames), tổng hợp giao $coder và lặp tự động."
        if (pipelineJob?.isActive != true) {
            tvHeaderStatus.text = "● Sẵn sàng • ${prefs.activeSlotCount} AI (${specs.size} Chuyên gia)"
        }
    }

    private fun updateWorkModeUi() {
        val isNew = prefs.workMode == WorkMode.NEW_PROJECT
        val activeBg = ContextCompat.getColor(this, R.color.primary)
        val idleBg = Color.parseColor("#E2E8F0")

        btnModeNew.backgroundTintList = ColorStateList.valueOf(if (isNew) activeBg else idleBg)
        btnModeNew.setTextColor(if (isNew) Color.WHITE else Color.parseColor("#334155"))

        btnModeContinue.backgroundTintList = ColorStateList.valueOf(if (!isNew) activeBg else idleBg)
        btnModeContinue.setTextColor(if (!isNew) Color.WHITE else Color.parseColor("#334155"))

        val coder = prefs.getCoderSlot().shortLabel
        if (isNew) {
            tvModeDescription.text = "Mở New Chat sạch trên cả ${prefs.activeSlotCount} AI và tự xây dựng dự án mới từ đầu."
        } else {
            tvModeDescription.text = "Giữ nguyên các tab chat đang mở, hỏi $coder tóm tắt hiện trạng rồi làm tiếp liền mạch."
        }
        val curVer = updateManager.getCurrentVersionName()
        tvVersionBadge.text = "v$curVer"
        tvCurrentAppVersion.text = "v$curVer"
        cbAutoUpdate.isChecked = prefs.autoUpdateEnabled
        updateRoleSummaries()
    }

    private fun loadGeneralSettingsIntoUi() {
        syncRoleSpinnersFromPrefs()
        syncMaxCyclesUi(prefs.maxCycles)
        cbRunFullCycles.isChecked = prefs.runFullCycles
        cbAutoExportDownload.isChecked = prefs.autoExportZipToDownload
        etStableSeconds.setText(prefs.stableSeconds.toString())
        updateRoleSummaries()
    }

    private fun syncMaxCyclesUi(value: Int) {
        val v = value.coerceIn(1, 50)
        prefs.maxCycles = v
        etStudioMaxCycles.setText(v.toString())
        etMaxCycles.setText(v.toString())
        tvCycleEtaEstimate.text = "Dự kiến ~${formatDurationShort(v * 210L)}"
    }

    private fun switchArchiveSubTab(index: Int) {
        activeArchiveSubTab = index
        subPanelProjects.visibility = if (index == 0) View.VISIBLE else View.GONE
        subPanelFiles.visibility = if (index == 1) View.VISIBLE else View.GONE
        subPanelLogs.visibility = if (index == 2) View.VISIBLE else View.GONE

        val activeBg = ContextCompat.getColor(this, R.color.primary)
        val idleBg = Color.parseColor("#E2E8F0")
        val idleText = Color.parseColor("#334155")
        val buttons = listOf(btnSubTabProjects, btnSubTabFiles, btnSubTabLogs)
        buttons.forEachIndexed { idx, btn ->
            val selected = idx == index
            btn.backgroundTintList = ColorStateList.valueOf(if (selected) activeBg else idleBg)
            btn.setTextColor(if (selected) Color.WHITE else idleText)
        }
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

        tvVersionBadge.setOnClickListener {
            switchTab(3)
            checkAndDownloadUpdate(isManual = true)
        }

        tvRoleAssignmentSummary.setOnClickListener { switchTab(1) }

        tvToggleAdvanced.setOnClickListener {
            setAdvancedDrawerExpanded(!advancedExpanded)
        }

        btnModeNew.setOnClickListener {
            prefs.workMode = WorkMode.NEW_PROJECT
            resumeStartCycleOffset = 0
            updateWorkModeUi()
        }
        btnModeContinue.setOnClickListener {
            prefs.workMode = WorkMode.CONTINUE_EXISTING
            updateWorkModeUi()
        }

        btnAddAiQuick.setOnClickListener {
            if (prefs.activeSlotCount >= AiSlot.entries.size) return@setOnClickListener
            prefs.activeSlotCount = prefs.activeSlotCount + 1
            setupWebViewPool()
            val newSlot = prefs.getActiveSlots().last()
            selectWebSlot(newSlot)
            updateWorkModeUi()
            refreshConfigSlotSpinnerLabels()
            renderLiveAiGrid()
            toast("Đã thêm ${newSlot.shortLabel} (tổng ${prefs.activeSlotCount} AI • ${prefs.getSpecialistSlots().size} Chuyên gia)!")
        }

        btnRemoveAiQuick.setOnClickListener {
            if (prefs.activeSlotCount <= 3) return@setOnClickListener
            val lastSlot = prefs.getActiveSlots().last()
            prefs.activeSlotCount = prefs.activeSlotCount - 1
            webBridge.removeSlotWebView(lastSlot)?.let { wv ->
                frameWebViewPool.removeView(wv)
                wv.destroy()
            }
            if (activeWebSlot == lastSlot) {
                activeWebSlot = AiSlot.SLOT_1
            }
            tabWebViews.text = "🤖\nCác AI (${prefs.activeSlotCount})"
            selectWebSlot(activeWebSlot)
            updateWorkModeUi()
            refreshConfigSlotSpinnerLabels()
            renderLiveAiGrid()
            toast("Đã giảm xuống ${prefs.activeSlotCount} AI để giải phóng RAM.")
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
        cbAutoExportDownload.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoExportZipToDownload = isChecked
        }
        btnPresetKotlin.setOnClickListener {
            applyRulePreset(
                "Kotlin Android",
                "Giữ nguyên applicationId và keystore ký APK; mỗi vòng sửa bắt buộc tăng versionCode (+1) và versionName; tuyệt đối không xóa tính năng cũ đang chạy tốt; không để hàm TODO() rỗng; giao diện tiếng Việt rõ ràng dễ thao tác 1 tay."
            )
        }
        btnPresetFlutter.setOnClickListener {
            applyRulePreset(
                "Flutter",
                "Giữ nguyên thư mục android/ và keystore; tăng versionName+buildNumber trong pubspec.yaml sau mỗi vòng; không dùng API đã deprecated; không cắt bỏ tính năng cũ; kiểm tra kỹ tràn chữ (ellipsis) trên màn hình điện thoại."
            )
        }
        btnPresetChromeExt.setOnClickListener {
            applyRulePreset(
                "Chrome Extension",
                "Tuân thủ Manifest V3 và CSP an toàn (cấm inline script/eval); tăng version trong manifest.json sau mỗi vòng; giữ nguyên toàn bộ tính năng cũ đang hoạt động; không nuốt lỗi catch im lặng."
            )
        }

        btnAttachFile.setOnClickListener {
            if (attachedInputs.size >= 4) {
                toast("Tối đa đính kèm 4 file/ảnh cùng lúc. Chạm vào thẻ để gỡ bớt.")
                return@setOnClickListener
            }
            pickFileLauncher.launch(arrayOf("*/*"))
        }
        btnAttachImage.setOnClickListener {
            if (attachedInputs.size >= 4) {
                toast("Tối đa đính kèm 4 file/ảnh cùng lúc. Chạm vào thẻ để gỡ bớt.")
                return@setOnClickListener
            }
            pickImageLauncher.launch(arrayOf("image/*"))
        }

        btnStartAuto.setOnClickListener { startAutonomousRun() }
        btnPauseResumeLive.setOnClickListener {
            if (!isPipelineRunning) return@setOnClickListener
            val nowPaused = engine.togglePause()
            updatePauseButtonUi(nowPaused)
            toast(if (nowPaused) "Đã tạm dừng — sẽ nghỉ gọn sau bước hiện tại." else "Đã tiếp tục chạy vòng lặp!")
        }
        btnAddRoundsLive.setOnClickListener { showAddRoundsLiveDialog() }
        btnStopAuto.setOnClickListener { stopAutonomousRun() }

        btnSubTabProjects.setOnClickListener {
            renderSavedProjects()
            switchArchiveSubTab(0)
        }
        btnSubTabFiles.setOnClickListener {
            renderZipHistory()
            switchArchiveSubTab(1)
        }
        btnSubTabLogs.setOnClickListener {
            switchArchiveSubTab(2)
            renderLogConsole(scrollToBottom = true)
        }

        btnLogFilterAll.setOnClickListener { setLogFilter(LogFilter.ALL) }
        btnLogFilterJourney.setOnClickListener { setLogFilter(LogFilter.JOURNEY) }
        btnLogFilterZip.setOnClickListener { setLogFilter(LogFilter.FILE_ZIP) }
        btnLogFilterErrors.setOnClickListener { setLogFilter(LogFilter.ERRORS) }

        findViewById<Button>(R.id.btnCopyErrors).setOnClickListener { copyErrorsOnlyToClipboard() }
        findViewById<Button>(R.id.btnCopyLogs).setOnClickListener { copyDiagnosticLogsToClipboard() }
        findViewById<Button>(R.id.btnExportReport).setOnClickListener { exportAndShareReport() }
        findViewById<Button>(R.id.btnClearLogs).setOnClickListener {
            flightRecorder.clear()
            renderLogConsole(scrollToBottom = false)
            toast("Đã xóa toàn bộ nhật ký hành trình.")
        }
        renderLogConsole(scrollToBottom = false)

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
        panelLogs.visibility = if (index == 2) View.VISIBLE else View.GONE
        panelSettings.visibility = if (index == 3) View.VISIBLE else View.GONE

        // Keep panelWebViews ALWAYS View.VISIBLE so Chromium v159/NgZone never freezes when viewing other tabs!
        panelWebViews.visibility = View.VISIBLE
        val webActive = (index == 1)
        panelWebViews.alpha = if (webActive) 1f else 0.01f
        panelWebViews.translationZ = if (webActive) 10f else -10f
        panelWebViews.isClickable = webActive
        panelWebViews.isFocusable = webActive

        panelStudio.translationZ = if (index == 0) 10f else 0f
        panelLogs.translationZ = if (index == 2) 10f else 0f
        panelSettings.translationZ = if (index == 3) 10f else 0f

        when (index) {
            0 -> panelStudio.bringToFront()
            1 -> panelWebViews.bringToFront()
            2 -> panelLogs.bringToFront()
            3 -> panelSettings.bringToFront()
        }

        val primaryColor = ContextCompat.getColor(this, R.color.primary)
        val mutedColor = ContextCompat.getColor(this, R.color.text_muted)
        val tabs = listOf(tabStudio, tabWebViews, tabLogs, tabSettings)
        tabs.forEachIndexed { idx, btn ->
            val selected = idx == index
            btn.backgroundTintList = null
            btn.setTextColor(if (selected) primaryColor else mutedColor)
            btn.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            if (selected) {
                btn.setBackgroundResource(R.drawable.bg_tab_active)
            } else {
                btn.setBackgroundColor(Color.TRANSPARENT)
            }
        }
    }

    private fun selectWebSlot(slot: AiSlot) {
        activeWebSlot = slot
        for (s in prefs.getActiveSlots()) {
            val wv = webBridge.getWebView(s) ?: continue
            val isActive = (s == slot)
            wv.visibility = View.VISIBLE
            wv.alpha = if (isActive) 1f else 0.01f
            wv.translationZ = if (isActive) 10f else 0f
            wv.isClickable = isActive
            wv.isFocusable = isActive
            wv.isFocusableInTouchMode = isActive
            if (isActive) {
                wv.bringToFront()
                wv.onResume()
                wv.resumeTimers()
            }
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

    private fun applyRulePreset(label: String, rulesText: String) {
        etProjectRules.setText(rulesText)
        prefs.lastProjectRules = rulesText
        setAdvancedDrawerExpanded(true)
        toast("Đã áp mẫu luật thép: $label")
    }

    private fun updatePauseButtonUi(isPaused: Boolean) {
        btnPauseResumeLive.text = if (isPaused) "▶" else "⏸"
        btnPauseResumeLive.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (isPaused) "#10B981" else "#F59E0B")
        )
    }

    private fun renderLiveAiGrid() {
        containerLiveAiGrid.removeAllViews()
        val slots = prefs.getActiveSlots()
        for (slot in slots) {
            val st = slotRuntimeStates[slot] ?: SlotRuntimeState.IDLE
            val (bgHex, textHex, strokeHex, suffix) = when (st) {
                SlotRuntimeState.RUNNING -> arrayOf("#FEF3C7", "#B45309", "#F59E0B", " •")
                SlotRuntimeState.DONE -> arrayOf("#DCFCE7", "#15803D", "#22C55E", " ✓")
                SlotRuntimeState.ERROR -> arrayOf("#FEE2E2", "#B91C1C", "#EF4444", " !")
                SlotRuntimeState.QUARANTINED -> arrayOf("#F1F5F9", "#94A3B8", "#CBD5E1", " ⏸")
                SlotRuntimeState.IDLE -> arrayOf("#F1F5F9", "#475569", "#CBD5E1", "")
            }
            val pill = TextView(this).apply {
                text = "${slot.shortLabel}$suffix"
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(textHex))
                background = makePillDrawable(
                    fillColor = Color.parseColor(bgHex),
                    strokeColor = Color.parseColor(strokeHex),
                    radiusDp = 10
                )
                setPadding(dp(8), dp(4), dp(8), dp(4))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.marginEnd = dp(5)
                layoutParams = lp
                setOnClickListener {
                    selectWebSlot(slot)
                    switchTab(1)
                    toast("Đang mở ${prefs.getRoleDisplayName(slot)}")
                }
            }
            containerLiveAiGrid.addView(pill)
        }
    }

    private fun autoExportCleanZipToDownloads(file: File, cycle: Int) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val cleanName = file.name.replace(Regex("^(?:dl_)?\\d+_"), "")
                    .ifBlank { "GeminiFlow_Vong_${cycle}.zip" }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, cleanName)
                        put(MediaStore.Downloads.MIME_TYPE, "application/zip")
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
                    file.copyTo(File(dlDir, cleanName), overwrite = true)
                }
                onLog("[AUTO-EXPORT] Đã tự xuất ZIP sạch vòng $cycle ra Download/: $cleanName")
            } catch (e: Exception) {
                onLog("[WARN] Tự xuất ZIP ra Download/ thất bại: ${e.message}")
            }
        }
    }

    private fun showAddRoundsLiveDialog() {
        if (!isPipelineRunning) return
        val options = arrayOf("+1 vòng", "+3 vòng", "+5 vòng", "+10 vòng")
        val deltas = intArrayOf(1, 3, 5, 10)
        AlertDialog.Builder(this)
            .setTitle("Thêm vòng trực tiếp (không cần dừng)")
            .setItems(options) { _, which ->
                val delta = deltas[which]
                val newTotal = engine.addExtraCycles(delta)
                syncMaxCyclesUi(newTotal)
                val displayTotal = resumeStartCycleOffset + newTotal
                toast("Đã cộng thêm +$delta vòng (tổng mục tiêu: $displayTotal vòng)!")
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun startEtaTicker() {
        etaTickerJob?.cancel()
        tvLiveEtaBar.visibility = View.VISIBLE
        etaTickerJob = lifecycleScope.launch {
            val clockFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
            while (isPipelineRunning) {
                val now = System.currentTimeMillis()
                val elapsedSec = ((now - runStartMs) / 1000L).coerceAtLeast(0L)
                val avgRoundSec = if (roundDurationsMs.isNotEmpty()) {
                    (roundDurationsMs.average() / 1000.0).toLong().coerceIn(60L, 900L)
                } else {
                    210L
                }
                val totalPlanned = engine.getDynamicMaxCycles().coerceAtLeast(1)
                val remainingRounds = (totalPlanned - completedRoundsThisRun).coerceAtLeast(0)
                val currentRoundElapsed = ((now - lastRoundFinishMs) / 1000L).coerceAtLeast(0L)
                val estRemainingSec = if (remainingRounds <= 0) {
                    0L
                } else {
                    ((remainingRounds - 1) * avgRoundSec) + (avgRoundSec - currentRoundElapsed).coerceAtLeast(25L)
                }
                val finishClock = clockFmt.format(Date(now + estRemainingSec * 1000L))
                val etaText = if (estRemainingSec > 0L) {
                    "⏱ Đã chạy ${formatElapsedClock(elapsedSec)} • Còn ~${formatDurationShort(estRemainingSec)} (dự kiến xong ~$finishClock)"
                } else {
                    "⏱ Đã chạy ${formatElapsedClock(elapsedSec)} • Đang hoàn tất vòng cuối..."
                }
                tvLiveEtaBar.text = etaText
                if (currentPhaseTitle.isNotBlank()) {
                    val remShort = if (estRemainingSec > 0L) " • Còn ~${formatDurationShort(estRemainingSec)}" else ""
                    tvHeaderStatus.text = "● $currentPhaseTitle • $currentPhaseProgress%$remShort"
                }
                delay(1000L)
            }
        }
    }

    private fun stopEtaTicker() {
        isPipelineRunning = false
        etaTickerJob?.cancel()
        etaTickerJob = null
    }

    private fun formatElapsedClock(totalSec: Long): String {
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%dh%02dp%02ds", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    private fun formatDurationShort(totalSec: Long): String {
        val mins = ((totalSec + 30L) / 60L).coerceAtLeast(1L)
        return if (mins >= 60L) {
            val h = mins / 60L
            val m = mins % 60L
            if (m == 0L) "${h}g" else "${h}g${m}p"
        } else {
            "${mins}p"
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
        btnPauseResumeLive.visibility = View.VISIBLE
        updatePauseButtonUi(false)
        btnAddRoundsLive.visibility = View.VISIBLE
        slotRuntimeStates.clear()
        renderLiveAiGrid()
        tvRoadmapPreview.visibility = View.GONE
        tvRoadmapPreview.text = ""
        containerCycleCards.removeAllViews()

        val mode = prefs.workMode
        val startOffset = if (mode == WorkMode.CONTINUE_EXISTING) resumeStartCycleOffset else 0
        runStartMs = System.currentTimeMillis()
        lastRoundFinishMs = runStartMs
        completedRoundsThisRun = 0
        roundDurationsMs.clear()
        currentPhaseTitle = "KHỞI ĐỘNG"
        currentPhaseProgress = 0
        isPipelineRunning = true

        OrchestratorForegroundService.startOrUpdate(
            this,
            "Đang chạy vòng lặp Đa-AI (${prefs.getManagerSlot().shortLabel} → Chuyên gia → ${prefs.getCoderSlot().shortLabel})..."
        )

        val chosenCycles = etStudioMaxCycles.text.toString().toIntOrNull() ?: prefs.maxCycles
        syncMaxCyclesUi(chosenCycles)
        prefs.runFullCycles = cbRunFullCycles.isChecked
        val rules = etProjectRules.text.toString().trim()
        prefs.lastProjectRules = rules
        val inputsSnapshot = attachedInputs.toList()
        startEtaTicker()
        pipelineJob = lifecycleScope.launch {
            try {
                engine.runHubAndSpokeLoop(
                    mode = mode,
                    masterGoal = goal,
                    projectRules = rules,
                    attachedInputs = inputsSnapshot,
                    startCycleOffset = startOffset
                )
            } finally {
                stopEtaTicker()
                btnStartAuto.isEnabled = true
                btnStopAuto.isEnabled = false
                btnPauseResumeLive.visibility = View.GONE
                btnAddRoundsLive.visibility = View.GONE
                OrchestratorForegroundService.stop(this@MainActivity)
            }
        }
    }

    private fun stopAutonomousRun() {
        stopEtaTicker()
        engine.stop()
        pipelineJob?.cancel()
        btnStartAuto.isEnabled = true
        btnStopAuto.isEnabled = false
        btnPauseResumeLive.visibility = View.GONE
        btnAddRoundsLive.visibility = View.GONE
        OrchestratorForegroundService.stop(this)
        updatePhaseBadgeStyle("ĐÃ DỪNG", Color.parseColor("#DC2626"), Color.parseColor("#FEF2F2"))
        tvLiveStepDetail.text = "Đã dừng vòng lặp điều phối theo yêu cầu."
        tvHeaderStatus.text = "● Đã dừng • ${prefs.activeSlotCount} AI"
        onLog("--- ĐÃ DỪNG VÒNG LẶP ---")
    }

    private fun updatePhaseBadgeStyle(label: String, textColor: Int, bgColor: Int) {
        tvPhaseBadge.text = label
        tvPhaseBadge.setTextColor(textColor)
        tvPhaseBadge.background = makePillDrawable(fillColor = bgColor, radiusDp = 12)
    }

    private fun renderSavedProjects() {
        containerSavedProjects.removeAllViews()
        val list = projectStore.getAll()
        btnSubTabProjects.text = "Dự án (${list.size})"

        if (list.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "Chưa có dự án nào được lưu.\nTiến trình sẽ tự động lưu lại ngay khi bạn bấm Chạy Vòng lặp Đa-AI."
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(28), dp(16), dp(28))
                setTextColor(Color.parseColor("#64748B"))
                setBackgroundResource(R.drawable.bg_card)
            }
            containerSavedProjects.addView(emptyTv)
            return
        }

        for (p in list) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = dp(8)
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
                            if (p.projectRules.isNotBlank()) {
                                etProjectRules.setText(p.projectRules)
                                setAdvancedDrawerExpanded(true)
                            }
                            prefs.workMode = WorkMode.CONTINUE_EXISTING
                            var restoredCount = 0
                            for ((slotName, savedUrl) in p.slotChatUrls) {
                                val slot = AiSlot.entries.firstOrNull { it.name == slotName }
                                if (slot != null && savedUrl.startsWith("http")) {
                                    webBridge.loadUrl(slot, savedUrl)
                                    restoredCount++
                                }
                            }
                            resumeStartCycleOffset = p.cyclesCompleted.coerceAtLeast(0)
                            updateWorkModeUi()
                            switchTab(0)
                            toast("Đã nạp dự án (đã xong ${p.cyclesCompleted} vòng) & mở lại $restoredCount link AI! Bấm Chạy để nối tiếp từ Vòng ${p.cyclesCompleted + 1}.")
                        }
                        .setNeutralButton("Xóa") { _, _ ->
                            projectStore.deleteById(p.id)
                            renderSavedProjects()
                        }
                        .setNegativeButton("Đóng", null)
                        .show()
                }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tvTop = TextView(this).apply {
                text = p.title
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#0F172A"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val isDone = p.status.contains("HOÀN", ignoreCase = true) || p.status.contains("XONG", ignoreCase = true)
            val tvBadge = TextView(this).apply {
                text = p.status
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                setTextColor(if (isDone) Color.parseColor("#059669") else Color.parseColor("#4F46E5"))
                background = makePillDrawable(
                    fillColor = if (isDone) Color.parseColor("#ECFDF5") else Color.parseColor("#EEF2FF"),
                    radiusDp = 10
                )
            }
            topRow.addView(tvTop)
            topRow.addView(tvBadge)

            val tvSub = TextView(this).apply {
                text = "${p.modeName} • ${p.cyclesCompleted} vòng • ${p.slotChatUrls.size} link AI • ${p.updatedAt}"
                textSize = 11f
                setPadding(0, dp(4), 0, 0)
                setTextColor(Color.parseColor("#475569"))
            }
            row.addView(topRow)
            row.addView(tvSub)
            containerSavedProjects.addView(row)
        }
    }

    private fun renderZipHistory() {
        containerZipHistory.removeAllViews()
        val files = webBridge.listSessionZipFiles()
        btnSubTabFiles.text = "Kho file (${files.size})"

        if (files.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "Chưa có file ZIP hoặc báo cáo soi lỗi nào được thu tự động."
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(28), dp(16), dp(28))
                setTextColor(Color.parseColor("#64748B"))
                setBackgroundResource(R.drawable.bg_card)
            }
            containerZipHistory.addView(emptyTv)
            return
        }

        val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())
        for (f in files) {
            val kb = (f.length() / 1024).coerceAtLeast(1)
            val isZip = f.name.endsWith(".zip", ignoreCase = true)
            val isAudit = f.name.startsWith("api_audit", ignoreCase = true)
            val isWebMap = f.name.startsWith("target_web_map", ignoreCase = true)
            val isHar = f.name.startsWith("har_api_catalog_", ignoreCase = true)
            val isInput = f.name.startsWith("input_", ignoreCase = true)
            val isHandoffJson = f.name.endsWith(".json", ignoreCase = true)

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = dp(8)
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

            val badgeText = when {
                isHar -> "HAR"
                isHandoffJson -> "JSON"
                isWebMap -> "WEB"
                isAudit -> "API"
                isZip -> "ZIP"
                isInput -> "IN"
                else -> "DIFF"
            }
            val badgeBg = when {
                isHar -> Color.parseColor("#F3E8FF")
                isHandoffJson -> Color.parseColor("#CFFAFE")
                isWebMap -> Color.parseColor("#CCFBF1")
                isAudit -> Color.parseColor("#FEF3C7")
                isZip -> Color.parseColor("#EEF2FF")
                isInput -> Color.parseColor("#E0F2FE")
                else -> Color.parseColor("#ECFDF5")
            }
            val badgeFg = when {
                isHar -> Color.parseColor("#6D28D9")
                isHandoffJson -> Color.parseColor("#0E7490")
                isWebMap -> Color.parseColor("#0F766E")
                isAudit -> Color.parseColor("#B45309")
                isZip -> Color.parseColor("#4F46E5")
                isInput -> Color.parseColor("#0369A1")
                else -> Color.parseColor("#059669")
            }

            val tvType = TextView(this).apply {
                text = badgeText
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setTextColor(badgeFg)
                background = makePillDrawable(fillColor = badgeBg, radiusDp = 8)
                val lp = LinearLayout.LayoutParams(dp(44), LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.marginEnd = dp(10)
                layoutParams = lp
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvName = TextView(this).apply {
                text = f.name
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#0F172A"))
            }
            val tvMeta = TextView(this).apply {
                text = "${kb} KB  •  ${fmt.format(Date(f.lastModified()))}"
                textSize = 11f
                setTextColor(Color.parseColor("#64748B"))
            }
            textCol.addView(tvName)
            textCol.addView(tvMeta)

            row.addView(tvType)
            row.addView(textCol)
            containerZipHistory.addView(row)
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
        val wvPkg = try { WebViewCompat.getCurrentWebViewPackage(this) } catch (_: Exception) { null }
        val wvInfo = if (wvPkg != null) "${wvPkg.packageName} v${wvPkg.versionName}" else "không rõ"
        val ramStr = try {
            val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            "${mi.availMem / (1024 * 1024)} MB trống / ${mi.totalMem / (1024 * 1024)} MB tổng"
        } catch (_: Exception) { "không rõ" }
        val (totalLines, errCount, warnCount) = flightRecorder.getStats()
        val sessionFiles = webBridge.getSessionFilesDir().listFiles()
            ?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        val fileTimeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

        return buildString {
            append("=== GEMINI FLOW - DNT FLIGHT RECORDER (v${updateManager.getCurrentVersionName()}) ===\n")
            append("Thời gian xuất: $nowStr\n")
            append("Thiết bị: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
            append("WebView: $wvInfo | Multi-Profile: ${if (webBridge.isMultiProfileSupported()) "BẬT" else "KHÔNG HỖ TRỢ"}\n")
            append("RAM: $ramStr | Thống kê log: $totalLines dòng, $errCount lỗi, $warnCount cảnh báo\n")
            append("Chế độ: ${if (prefs.workMode == WorkMode.NEW_PROJECT) "Dự án MỚI" else "Dự án CÓ SẴN"} | Số vòng: ${prefs.maxCycles} | Chạy đủ vòng: ${if (prefs.runFullCycles) "BẬT" else "TẮT"}\n")
            append("Đội hình (${activeSlots.size} TK): Manager=${prefs.getManagerSlot().shortLabel}, Coder=${prefs.getCoderSlot().shortLabel}, Chuyên gia=${prefs.getSpecialistSlots().joinToString(",") { it.shortLabel }}\n")
            append("\n--- TRẠNG THÁI TỪNG AI ---\n")
            for (s in activeSlots) {
                val cfg = prefs.getSlotConfig(s)
                val curUrl = liveUrls[s.name] ?: cfg.url
                append("- ${s.shortLabel}: Model=${cfg.geminiModel.labelVi} | Mode=${cfg.webMode.labelVi} | URL=$curUrl\n")
            }
            append("\n--- KHO FILE PHIÊN HIỆN TẠI (${sessionFiles.size} tệp) ---\n")
            if (sessionFiles.isEmpty()) {
                append("(Chưa có file nào trong session_files/)\n")
            } else {
                for (f in sessionFiles.take(30)) {
                    val kb = (f.length() / 1024).coerceAtLeast(1)
                    append("- ${f.name} | ${kb} KB | ${fileTimeFmt.format(Date(f.lastModified()))}\n")
                }
            }
            append("\n--- NHẬT KÝ HÀNH TRÌNH CHI TIẾT (CHƯA LỌC) ---\n")
            append(flightRecorder.getAllFormattedText().ifBlank { "(Chưa có nhật ký chạy)" })
        }
    }

    private fun copyErrorsOnlyToClipboard() {
        lifecycleScope.launch {
            val activeSlots = prefs.getActiveSlots()
            val liveUrls = webBridge.getCurrentUrlsMap(activeSlots)
            val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            val wvPkg = try { WebViewCompat.getCurrentWebViewPackage(this@MainActivity) } catch (_: Exception) { null }
            val wvInfo = if (wvPkg != null) "${wvPkg.packageName} v${wvPkg.versionName}" else "không rõ"
            val (totalLines, errCount, warnCount) = flightRecorder.getStats()
            val sessionFiles = webBridge.getSessionFilesDir().listFiles()
                ?.filter { it.isFile }
                ?.sortedByDescending { it.lastModified() }
                ?.take(10)
                ?: emptyList()
            val report = buildString {
                append("Báo lỗi Gemini Flow - DNT v${updateManager.getCurrentVersionName()} ($nowStr)\n")
                append("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) | ${Build.MANUFACTURER} ${Build.MODEL} | WebView: $wvInfo\n")
                append("Thống kê: $totalLines dòng | $errCount lỗi | $warnCount cảnh báo | Trạng thái: ${tvHeaderStatus.text}\n")
                append("Đội hình: Manager=${prefs.getManagerSlot().shortLabel}, Coder=${prefs.getCoderSlot().shortLabel} (${liveUrls[prefs.getCoderSlot().name] ?: "?"})\n")
                if (sessionFiles.isNotEmpty()) {
                    append("File gần nhất: ${sessionFiles.joinToString(", ") { "${it.name} (${(it.length() / 1024).coerceAtLeast(1)}KB)" }}\n")
                }
                append("```text\n")
                append(flightRecorder.getErrorReportText().trimEnd())
                append("\n```")
            }
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Gemini Flow Error Report", report))
            toast("Đã copy gói báo lỗi ($errCount lỗi, $warnCount cảnh báo)! Dán trực tiếp lên chat để sửa ngay.")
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
            val isDone = progress >= 100 || phaseLabel.contains("HOÀN", ignoreCase = true)
            updatePhaseBadgeStyle(
                label = phaseLabel,
                textColor = if (isDone) Color.parseColor("#059669") else ContextCompat.getColor(this, R.color.primary),
                bgColor = if (isDone) Color.parseColor("#ECFDF5") else Color.parseColor("#EEF2FF")
            )
            currentPhaseTitle = phaseLabel
            currentPhaseProgress = progress
            progressPipeline.progress = progress
            tvLiveStepDetail.text = detail
            if (!isPipelineRunning) {
                tvHeaderStatus.text = "● $phaseLabel • $progress%"
            }
            OrchestratorForegroundService.startOrUpdate(this, "$phaseLabel: $detail", progress)
        }
    }

    private fun setLogFilter(filter: LogFilter) {
        activeLogFilter = filter
        val activeBg = ContextCompat.getColor(this, R.color.primary)
        val idleBg = Color.parseColor("#E2E8F0")
        val idleText = Color.parseColor("#334155")
        val pairs = listOf(
            LogFilter.ALL to btnLogFilterAll,
            LogFilter.JOURNEY to btnLogFilterJourney,
            LogFilter.FILE_ZIP to btnLogFilterZip,
            LogFilter.ERRORS to btnLogFilterErrors
        )
        for ((f, btn) in pairs) {
            val selected = f == filter
            btn.backgroundTintList = ColorStateList.valueOf(if (selected) activeBg else idleBg)
            btn.setTextColor(if (selected) Color.WHITE else idleText)
            btn.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        renderLogConsole(scrollToBottom = true)
    }

    private fun isLogScrollNearBottom(): Boolean {
        val child = scrollLogs.getChildAt(0) ?: return true
        val diff = child.bottom - (scrollLogs.height + scrollLogs.scrollY)
        return diff <= dp(72)
    }

    private fun renderLogConsole(scrollToBottom: Boolean) {
        val wasNearBottom = isLogScrollNearBottom()
        val savedScrollY = scrollLogs.scrollY
        val (total, errs, warns) = flightRecorder.getStats()
        val filteredAll = flightRecorder.getFilteredEntries(activeLogFilter)
        val displayList = if (filteredAll.size > 400) filteredAll.takeLast(400) else filteredAll
        val errBadge = errs + warns
        btnLogFilterErrors.text = if (errBadge > 0) "Lỗi/CB ($errBadge)" else "Lỗi/CB"
        tvLogStats.text = "Hiển thị ${displayList.size}/$total dòng • $errs lỗi • $warns cảnh báo" +
            if (!wasNearBottom && !scrollToBottom && activeArchiveSubTab == 2) " • Đang tạm giữ vị trí cuộn" else ""
        btnSubTabLogs.text = if (errs > 0) "Log ($errs lỗi)" else "Log (${formatCompactCount(total)})"
        if (displayList.isEmpty()) {
            tvLogConsole.text = if (total == 0) "Chưa có nhật ký chạy." else "Không có dòng nào khớp bộ lọc hiện tại."
            return
        }
        val sb = SpannableStringBuilder()
        for (entry in displayList) {
            val start = sb.length
            sb.append(entry.formatted()).append("\n")
            val color = when (entry.severity) {
                LogSeverity.ERROR -> Color.parseColor("#FCA5A5")
                LogSeverity.WARN -> Color.parseColor("#FCD34D")
                LogSeverity.FILE -> Color.parseColor("#6EE7B7")
                LogSeverity.PHASE -> Color.parseColor("#7DD3FC")
                LogSeverity.TRACE -> Color.parseColor("#94A3B8")
                LogSeverity.INFO -> Color.parseColor("#E2E8F0")
            }
            sb.setSpan(ForegroundColorSpan(color), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        tvLogConsole.text = sb
        if (activeArchiveSubTab == 2) {
            scrollLogs.post {
                if (scrollToBottom || wasNearBottom) {
                    val child = scrollLogs.getChildAt(0)
                    if (child != null) {
                        scrollLogs.scrollTo(0, (child.bottom - scrollLogs.height).coerceAtLeast(0))
                    }
                } else {
                    scrollLogs.scrollTo(0, savedScrollY)
                }
            }
        }
    }

    override fun onLog(line: String) {
        flightRecorder.record(line)
        runOnUiThread {
            if (activeArchiveSubTab == 2) {
                if (!logRefreshScheduled) {
                    logRefreshScheduled = true
                    uiHandler.postDelayed({
                        logRefreshScheduled = false
                        if (activeArchiveSubTab == 2) {
                            renderLogConsole(scrollToBottom = false)
                        }
                    }, 350L)
                }
            } else {
                val (total, errs, warns) = flightRecorder.getStats()
                val errBadge = errs + warns
                btnLogFilterErrors.text = if (errBadge > 0) "Lỗi/CB ($errBadge)" else "Lỗi/CB"
                tvLogStats.text = "$total dòng • $errs lỗi • $warns cảnh báo (Tự lưu lịch sử)"
                btnSubTabLogs.text = if (errs > 0) "Log ($errs lỗi)" else "Log (${formatCompactCount(total)})"
            }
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
                    append("$mark GĐ ${st.stageNumber} [${st.phaseLabelVi()}]: ${st.title}\n")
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
                    setBackgroundResource(R.drawable.bg_item_row)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.bottomMargin = dp(8)
                    layoutParams = lp
                }
                val tvTitle = TextView(this).apply {
                    text = "Vòng ${c.cycleNumber}: ${c.goal}  [${c.stage.labelVi}]"
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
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
                        setPadding(0, dp(3), 0, 0)
                        setTextColor(Color.parseColor("#475569"))
                    }
                    card.addView(tvSpecs)
                }
                if (c.attachedFileName.isNotBlank()) {
                    val tvFile = TextView(this).apply {
                        text = "File phân tích: ${c.attachedFileName}"
                        textSize = 11f
                        setPadding(0, dp(2), 0, 0)
                        setTextColor(Color.parseColor("#0284C7"))
                    }
                    card.addView(tvFile)
                }
                if (c.humanReport.isNotBlank()) {
                    val tvReport = TextView(this).apply {
                        text = c.humanReport
                        textSize = 12f
                        setPadding(0, dp(5), 0, 0)
                        setTextColor(Color.parseColor("#0F172A"))
                    }
                    card.addView(tvReport)
                }
                containerCycleCards.addView(card)
            }
        }
    }

    override fun onSlotStateChanged(slot: AiSlot, state: SlotRuntimeState) {
        runOnUiThread {
            slotRuntimeStates[slot] = state
            renderLiveAiGrid()
        }
    }

    override fun onZipProduced(zipFile: File, cycle: Int, isClean: Boolean) {
        if (prefs.autoExportZipToDownload && isClean) {
            autoExportCleanZipToDownloads(zipFile, cycle)
        }
    }

    override fun onRoundCompleted(cycle: Int, maxCycles: Int, humanSummary: String) {
        runOnUiThread {
            val now = System.currentTimeMillis()
            val dur = (now - lastRoundFinishMs).coerceIn(20_000L, 1_800_000L)
            roundDurationsMs.add(dur)
            if (roundDurationsMs.size > 6) roundDurationsMs.removeAt(0)
            lastRoundFinishMs = now
            completedRoundsThisRun++
            resumeStartCycleOffset = cycle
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
            renderZipHistory()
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
            updatePhaseBadgeStyle("LỖI", Color.parseColor("#DC2626"), Color.parseColor("#FEF2F2"))
            tvLiveStepDetail.text = message
            tvHeaderStatus.text = "● Cần chú ý"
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

    private fun formatCompactCount(n: Int): String {
        return if (n >= 1000) String.format(java.util.Locale.US, "%.1fk", n / 1000.0) else n.toString()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        webBridge.getWebView(activeWebSlot)?.resumeTimers()
    }

    override fun onDestroy() {
        engine.stop()
        OrchestratorForegroundService.stop(this)
        super.onDestroy()
    }
}
