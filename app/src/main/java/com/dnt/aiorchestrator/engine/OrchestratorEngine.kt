package com.dnt.aiorchestrator.engine

import com.dnt.aiorchestrator.model.AiSlot
import com.dnt.aiorchestrator.model.CycleStage
import com.dnt.aiorchestrator.model.LoopCycleCard
import com.dnt.aiorchestrator.model.ProjectRecord
import com.dnt.aiorchestrator.model.RoadmapStage
import com.dnt.aiorchestrator.model.SlotRuntimeState
import com.dnt.aiorchestrator.model.SpecialistAssignment
import com.dnt.aiorchestrator.model.WorkMode
import com.dnt.aiorchestrator.storage.PrefsManager
import com.dnt.aiorchestrator.storage.ProjectStore
import com.dnt.aiorchestrator.web.AiWebBridge
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class OrchestratorEngine(
    private val bridge: AiWebBridge,
    private val prefs: PrefsManager,
    private val projectStore: ProjectStore,
    private val listener: EngineListener
) {

    interface EngineListener {
        fun onPhaseChanged(phaseLabel: String, progress: Int, detail: String)
        fun onLog(line: String)
        fun onRoadmapUpdated(blueprintSummary: String, stages: List<RoadmapStage>)
        fun onCyclesUpdated(cycles: List<LoopCycleCard>)
        fun onRoundCompleted(cycle: Int, maxCycles: Int, humanSummary: String)
        fun onProjectsUpdated()
        fun onCompleted(finalReport: String, totalCycles: Int)
        fun onError(message: String)
        fun onSlotStateChanged(slot: AiSlot, state: SlotRuntimeState) {}
        fun onZipProduced(zipFile: File, cycle: Int, isClean: Boolean) {}
    }

    companion object {
        fun isQuotaOrAuthError(reply: String): Boolean {
            val low = reply.lowercase(Locale.US)
            if (low.isBlank()) return false
            val hints = listOf(
                "quota", "rate limit", "too many requests", "limit reached",
                "hết lượt", "giới hạn lượt", "đạt giới hạn", "sign in", "đăng nhập lại",
                "session expired", "phiên đăng nhập đã hết hạn"
            )
            return hints.any { low.contains(it) }
        }
    }

    @Volatile
    private var cancelled = false

    private val paused = AtomicBoolean(false)

    private val dynamicMaxCycles = AtomicInteger(5)

    @Volatile
    private var currentStartOffset: Int = 0

    private var lastReport: String = ""

    fun getLastReport(): String = lastReport

    fun getDynamicMaxCycles(): Int = dynamicMaxCycles.get()

    fun addExtraCycles(delta: Int): Int {
        val add = delta.coerceIn(1, 20)
        val cur = dynamicMaxCycles.get()
        val next = (cur + add).coerceAtMost(50)
        dynamicMaxCycles.set(next)
        val displayTotal = currentStartOffset + next
        listener.onLog("[ĐIỀU PHỐI] Đã cộng thêm +${next - cur} vòng trực tiếp (tổng mục tiêu mới: $displayTotal vòng)!")
        return next
    }

    fun isPaused(): Boolean = paused.get()

    fun togglePause(): Boolean {
        val next = !paused.get()
        paused.set(next)
        if (next) {
            listener.onLog("[ĐIỀU PHỐI] Đã bấm TẠM DỪNG — hệ thống sẽ dừng gọn sau khi xong bước hiện tại.")
        } else {
            listener.onLog("[ĐIỀU PHỐI] Đã bấm TIẾP TỤC — vòng lặp chạy nối tiếp ngay!")
        }
        return next
    }

    private suspend fun waitIfPaused(contextLabel: String) {
        if (!paused.get() || cancelled) return
        listener.onPhaseChanged("TẠM DỪNG", 0, "Đang tạm dừng trước bước: $contextLabel. Bấm ▶ để chạy tiếp.")
        while (paused.get() && !cancelled) {
            delay(500L)
        }
    }

    fun stop() {
        paused.set(false)
        cancelled = true
        bridge.cancelAllPending()
    }

    suspend fun runHubAndSpokeLoop(
        mode: WorkMode,
        masterGoal: String,
        projectRules: String = "",
        attachedInputs: List<ProcessedInputFile> = emptyList(),
        startCycleOffset: Int = 0
    ) {
        cancelled = false
        paused.set(false)
        currentStartOffset = startCycleOffset.coerceAtLeast(0)
        val managerSlot = prefs.getManagerSlot()
        val coderSlot = prefs.getCoderSlot()
        var specialists = prefs.getSpecialistSlots()
        val initialMaxCycles = prefs.maxCycles.coerceIn(1, 50)
        dynamicMaxCycles.set(initialMaxCycles)
        val runFullCycles = prefs.runFullCycles
        val autoTracks = listOf(
            "Rà soát & vá lỗi logic nghiệp vụ, dữ liệu, đồng bộ trạng thái và xử lý ngoại lệ",
            "Rà soát & sửa lỗi luồng thao tác chính, trường hợp biên (null, mạng chậm, rỗng dữ liệu)",
            "Nâng cấp giao diện, bố cục 1 tay, cuộn mượt và thông báo trực quan",
            "Nâng cấp hiệu năng, chạy nền ổn định, quản lý bộ nhớ và tốc độ phản hồi",
            "Nâng cấp tính năng tiện ích giá trị cao và tự động hóa thông minh cho người dùng",
            "Kiểm thử hồi quy toàn diện mọi nâng cấp vừa làm, vá sạch lỗi phát sinh"
        )

        val projectId = "proj_${System.currentTimeMillis()}"
        val shortTitle = masterGoal.trim().lines().firstOrNull()?.take(52) ?: "Dự án AI"
        val cycles = ArrayList<LoopCycleCard>()
        val roundSummaries = ArrayList<String>()
        val seenGoals = HashSet<String>()
        var consecutiveRepeats = 0
        var lastRoundWasUpgrade = false
        var trackCursor = 0
        val report = StringBuilder()

        report.append("# Báo cáo Điều phối Gemini Flow - DNT (v1.0.44)\n\n")
        report.append("- **Chế độ:** ").append(if (mode == WorkMode.NEW_PROJECT) "Dự án MỚI" else "Dự án CÓ SẴN").append("\n")
        report.append("- **TK Tổng hợp (Manager):** ").append(managerSlot.shortLabel).append("\n")
        report.append("- **TK Chuyên Lập trình (Coder):** ").append(coderSlot.shortLabel).append("\n")
        report.append("- **Đội Chuyên gia (${specialists.size} con):** ").append(specialists.joinToString(", ") { it.shortLabel }).append("\n")
        report.append("- **Yêu cầu tổng:** ").append(masterGoal.trim()).append("\n\n")

        saveProjectProgress(projectId, shortTitle, masterGoal, mode, 0, "Đang khởi tạo...", "", roundSummaries, projectRules)

        try {
            var latestCoderData = ""
            var previousCodeZip: File? = null
            var latestCodeFile: File? = null
            var latestDiffReport: ZipDiffReport? = null
            var architectureBlueprint = ""
            val roadmapStages = ArrayList<RoadmapStage>()
            val deferredBacklog = ArrayList<String>()
            val slotAvgLatencyMs = LinkedHashMap<AiSlot, Long>()
            val consecutiveSlotFailures = LinkedHashMap<AiSlot, Int>()
            val quarantinedSlots = HashSet<AiSlot>()
            for (sl in prefs.getActiveSlots()) {
                listener.onSlotStateChanged(sl, SlotRuntimeState.IDLE)
            }

            // ==================== STEP 0: PREPARE SESSIONS ====================
            if (mode == WorkMode.NEW_PROJECT) {
                listener.onPhaseChanged(
                    "MỞ CHAT MỚI",
                    5,
                    "Đang tự mở New Chat & áp model mặc định trên cả ${prefs.activeSlotCount} tài khoản..."
                )
                listener.onLog("=== DỰ ÁN MỚI: TỰ MỞ NEW CHAT CẢ ${prefs.activeSlotCount} TÀI KHOẢN ===")
                coroutineScope {
                    prefs.getActiveSlots().map { slot ->
                        val cfg = prefs.getSlotConfig(slot)
                        async { bridge.openFreshNewChat(slot, cfg.url, cfg.geminiModel, cfg.webMode) }
                    }.awaitAll()
                }
                if (cancelled) return
            } else {
                val userAttachedZip = attachedInputs.firstOrNull { it.kind == "ZIP" }?.storedFile
                listener.onPhaseChanged(
                    "GIỮ MẠCH DỰ ÁN CŨ",
                    8,
                    "Giữ nguyên link chat cũ, tự lấy file ZIP gốc (3 tầng) & hỏi ${coderSlot.shortLabel} tóm tắt..."
                )
                listener.onLog("=== DỰ ÁN CÓ SẴN: GIỮ LINK CHAT CŨ & THU MÃ NGUỒN GỐC 3 TẦNG ===")

                // Tier 1: User already attached a ZIP on Studio screen
                if (userAttachedZip != null && userAttachedZip.exists()) {
                    latestCodeFile = userAttachedZip
                    latestDiffReport = ZipDiffAnalyzer.analyze(null, userAttachedZip, userAttachedZip.parentFile ?: File("."), 0)
                    listener.onLog("[ZIP] Tầng 1: Dùng ngay file ZIP người dùng đính kèm (${userAttachedZip.name}) làm gốc — không cần bắt Coder xuất lại ZIP.")
                    listener.onLog("[CÂY THƯ MỤC GỐC] ${latestDiffReport?.humanBadge}")
                }

                coroutineScope {
                    val otherSlots = prefs.getActiveSlots().filter { it != coderSlot }
                    val prepJobs = otherSlots.map { slot ->
                        val cfg = prefs.getSlotConfig(slot)
                        async {
                            if (bridge.isOnExistingChatUrl(slot)) {
                                listener.onLog("[${slot.shortLabel}] Giữ nguyên luồng chat cũ đang mở để liền mạch.")
                                bridge.applyPreferredModelAndMode(slot, cfg.geminiModel, cfg.webMode)
                            } else {
                                bridge.openFreshNewChat(slot, cfg.url, cfg.geminiModel, cfg.webMode)
                            }
                        }
                    }
                    val summaryJob = async {
                        val coderCfg = prefs.getSlotConfig(coderSlot)
                        bridge.applyPreferredModelAndMode(coderSlot, coderCfg.geminiModel, coderCfg.webMode)

                        // Tier 2: 0-token pre-scan of existing Coder chat before sending summary prompt
                        if (latestCodeFile == null) {
                            listener.onLog("[ZIP] Tầng 2 (0-token): Quét trước file .zip sẵn có trên đoạn chat cũ của ${coderSlot.shortLabel}...")
                            val preCaptured = bridge.tryCaptureLatestFileFromReply(
                                slot = coderSlot,
                                maxWaitSeconds = 8,
                                allowDownloadFallback = false,
                                onlyLatestResponse = false
                            )
                            if (preCaptured != null && preCaptured.exists() && preCaptured.name.endsWith(".zip", ignoreCase = true)) {
                                latestCodeFile = preCaptured
                                listener.onLog("[ZIP] Tầng 2 thành công: Thu sẵn ${preCaptured.name} (${preCaptured.length() / 1024} KB) từ đoạn chat cũ!")
                            }
                        }

                        // Tier 3: Ask Coder to export latest ZIP only if Tiers 1 & 2 did not yield a ZIP
                        val needZipFromCoder = (latestCodeFile == null)
                        if (needZipFromCoder) {
                            listener.onLog("[ZIP] Tầng 3: Chưa có file .zip gốc — yêu cầu ${coderSlot.shortLabel} tóm tắt KÈM xuất file .zip bản mới nhất.")
                        }
                        bridge.sendPromptWithRetry(
                            slot = coderSlot,
                            prompt = buildAutoSummaryPrompt(requestZipExport = needZipFromCoder),
                            stableSeconds = prefs.stableSeconds,
                            maxRetries = prefs.maxRetries,
                            timeoutMs = if (needZipFromCoder) 420_000L else 240_000L,
                            allowPromptResend = false
                        )
                    }
                    prepJobs.awaitAll()
                    latestCoderData = summaryJob.await()
                }
                if (cancelled) return

                if (latestCodeFile == null) {
                    val afterSummaryFile = bridge.tryCaptureLatestFileFromReply(coderSlot, maxWaitSeconds = 16, allowDownloadFallback = true, onlyLatestResponse = true)
                    if (afterSummaryFile != null && afterSummaryFile.exists()) {
                        latestCodeFile = afterSummaryFile
                        listener.onLog("[ZIP] Tầng 3 thành công: Đã thu file dự án mới nhất từ ${coderSlot.shortLabel}: ${afterSummaryFile.name}")
                    } else {
                        listener.onLog("[WARN] Chưa thu được file .zip gốc từ ${coderSlot.shortLabel} — sẽ tiếp tục bằng bản tóm tắt hiện trạng & cấu trúc chữ.")
                    }
                }
                if (latestCodeFile != null && latestDiffReport == null && latestCodeFile.name.endsWith(".zip", ignoreCase = true)) {
                    latestDiffReport = ZipDiffAnalyzer.analyze(null, latestCodeFile, latestCodeFile.parentFile ?: File("."), 0)
                    listener.onLog("[CÂY THƯ MỤC GỐC] ${latestDiffReport?.humanBadge}")
                }
                listener.onLog("Đã nhận bản tóm tắt hiện trạng từ ${coderSlot.shortLabel} (${latestCoderData.length} ký tự).")
                report.append("## 0. Hiện trạng dự án đang làm dở (từ ${coderSlot.shortLabel})\n\n")
                report.append(latestCoderData).append("\n\n")
            }

            // ==================== PRE-FLIGHT CHECK (2s PARALLEL) ====================
            listener.onPhaseChanged(
                "KIỂM TRA ĐỘI HÌNH",
                9,
                "Đang kiểm tra trạng thái đăng nhập của ${prefs.activeSlotCount} tài khoản AI..."
            )
            val readinessMap = coroutineScope {
                prefs.getActiveSlots().map { s ->
                    async { Pair(s, bridge.isSlotReady(s)) }
                }.awaitAll().toMap()
            }
            if (cancelled) return
            val missingCore = ArrayList<String>()
            if (readinessMap[managerSlot] != true) missingCore.add("${managerSlot.shortLabel} (Tổng hợp)")
            if (readinessMap[coderSlot] != true) missingCore.add("${coderSlot.shortLabel} (Code)")
            if (missingCore.isNotEmpty()) {
                val errMsg = "Tài khoản ${missingCore.joinToString(", ")} chưa đăng nhập hoặc chưa mở khung chat! Hãy vào tab 'Các AI' kiểm tra rồi chạy lại."
                listener.onLog("[PRE-FLIGHT LỖI] $errMsg")
                listener.onError(errMsg)
                return
            }
            val readySpecs = specialists.filter { readinessMap[it] == true }
            val unreadySpecs = specialists.filter { readinessMap[it] != true }
            if (unreadySpecs.isNotEmpty()) {
                listener.onLog("[PRE-FLIGHT] Tạm bỏ qua ${unreadySpecs.joinToString(", ") { it.shortLabel }} (chưa đăng nhập) để không kéo chậm đội hình.")
            }
            if (readySpecs.isNotEmpty()) {
                specialists = readySpecs
                listener.onLog("[PRE-FLIGHT OK] Sẵn sàng: ${managerSlot.shortLabel} (Manager), ${coderSlot.shortLabel} (Coder) + ${specialists.size} Chuyên gia (${specialists.joinToString(", ") { it.shortLabel }}).")
            } else {
                listener.onLog("[PRE-FLIGHT CẢNH BÁO] Chưa có Chuyên gia nào đăng nhập sẵn — sẽ thử tiếp với danh sách mặc định.")
            }

            // ==================== STEP 0.4: 0-TOKEN TARGET WEB & API INSPECTOR ====================
            var targetWebMap: TargetWebMapResult? = null
            if (TargetWebInspector.extractUrlsFromPrompt(masterGoal).isNotEmpty()) {
                listener.onPhaseChanged(
                    "SOI WEB MỤC TIÊU",
                    9,
                    "Đang soi thực tế cấu trúc trang web, phân hệ & endpoint API (0-token)..."
                )
                listener.onLog("=== BƯỚC 0.4: SOI THỰC TẾ CẤU TRÚC WEB & API MỤC TIÊU (0-TOKEN) ===")
                targetWebMap = TargetWebInspector.inspectUrlsInPrompt(masterGoal, bridge.getSessionFilesDir())
                if (targetWebMap != null) {
                    listener.onLog("[SOI WEB MỤC TIÊU] Đã tạo ${targetWebMap.mapFile.name} (${targetWebMap.discoveredRouteCount} phân hệ, ${targetWebMap.discoveredApiCount} endpoint API).")
                    report.append("## 0.4. Bản đồ Web & API Mục tiêu (Soi thực tế 0-token)\n\n")
                    report.append("```text\n").append(targetWebMap.compactSummary).append("\n```\n\n")
                    listener.onProjectsUpdated()
                }
            }

            // ==================== STEP 0.5: MASTER BLUEPRINT & STAGED ROADMAP ====================
            listener.onPhaseChanged(
                "LẬP LỘ TRÌNH $initialMaxCycles GIAI ĐOẠN",
                10,
                "${managerSlot.shortLabel} đang thiết kế kiến trúc tổng thể & chia nhỏ thành $initialMaxCycles giai đoạn..."
            )
            listener.onLog("=== BƯỚC 0.5: ${managerSlot.shortLabel} LẬP BẢN THIẾT KẾ & LỘ TRÌNH $initialMaxCycles GIAI ĐOẠN ===")
            val primaryInputFile = attachedInputs.firstOrNull { it.kind == "HAR" }?.storedFile
                ?: attachedInputs.firstOrNull { it.kind != "IMAGE" }?.storedFile
                ?: attachedInputs.firstOrNull()?.storedFile
            val imageInputFile = attachedInputs.firstOrNull { it.kind == "IMAGE" }?.storedFile
            val zipInputFile = attachedInputs.firstOrNull { it.kind == "ZIP" }?.storedFile
            if (zipInputFile != null && latestCodeFile == null) {
                latestCodeFile = zipInputFile
                latestDiffReport = ZipDiffAnalyzer.analyze(null, zipInputFile, zipInputFile.parentFile ?: File("."), 0)
                listener.onLog("[FILE ĐẦU VÀO ZIP] Đã nạp ${zipInputFile.name} làm mã nguồn gốc.")
            }
            val attachedInputContextBlock = if (attachedInputs.isNotEmpty()) {
                listener.onLog("[TÀI LIỆU / ẢNH ĐẦU VÀO] Đã nạp ${attachedInputs.size} tệp: ${attachedInputs.joinToString(", ") { it.storedFile.name }}")
                buildString {
                    append("\n[TÀI LIỆU / API / ẢNH ĐẦU VÀO DO NGƯỜI DÙNG ĐÍNH KÈM — DÙNG ĐÚNG 100%]\n")
                    for (inp in attachedInputs) {
                        append(inp.compactSummary).append("\n\n")
                    }
                }.take(1900)
            } else ""

            val webMapContextBlock = if (targetWebMap != null) {
                "\n[BẢN ĐỒ WEB & API MỤC TIÊU — ĐÃ SOI THỰC TẾ 0-TOKEN]\n${targetWebMap.compactSummary}\n" +
                    "QUY TẮC CỨNG: Dựa đúng vào các phân hệ & API thật ở trên; nếu không có REST API công khai, BẮT BUỘC thiết kế WebView Bridge / DOM Extractor hoặc xuất-nhập file, CẤM đoán mò /api/.\n"
            } else ""
            val roadmapPrompt = buildMasterRoadmapPrompt(
                mode = mode,
                maxCycles = initialMaxCycles,
                masterGoal = masterGoal,
                projectRules = projectRules,
                latestCoderData = (latestCoderData + attachedInputContextBlock + webMapContextBlock).trim()
            )
            val roadmapReply = bridge.sendPromptWithRetry(
                managerSlot,
                roadmapPrompt,
                prefs.stableSeconds,
                prefs.maxRetries,
                attachFile = primaryInputFile ?: imageInputFile
            )
            if (cancelled) return
            val parsedPlan = parseMasterRoadmap(roadmapReply, mode, initialMaxCycles, masterGoal)
            architectureBlueprint = parsedPlan.first
            roadmapStages.clear()
            roadmapStages.addAll(parsedPlan.second)
            listener.onRoadmapUpdated(architectureBlueprint, roadmapStages.toList())
            listener.onLog("Đã chốt Bản thiết kế & Lộ trình ${roadmapStages.size} giai đoạn:")
            for (st in roadmapStages) {
                listener.onLog("  GĐ ${st.stageNumber} [${st.phase}]: ${st.title}")
            }
            report.append("## 0.5. Bản thiết kế Kiến trúc & Lộ trình ${roadmapStages.size} Giai đoạn\n\n")
            if (architectureBlueprint.isNotBlank()) {
                report.append("**Kiến trúc tổng thể:** ").append(architectureBlueprint).append("\n\n")
            }
            for (st in roadmapStages) {
                report.append("- Giai đoạn ${st.stageNumber} `[${st.phase}]`: **${st.title}** — Tiêu chí đạt: ${st.acceptanceCriteria}\n")
            }
            report.append("\n")
            saveProjectProgress(
                projectId, shortTitle, masterGoal, mode,
                0, "Đã lập lộ trình ${roadmapStages.size} giai đoạn",
                architectureBlueprint.take(300),
                roundSummaries, projectRules,
                architectureBlueprint, formatRoadmapLines(roadmapStages, 0)
            )

            // ==================== AUTONOMOUS HUB-AND-SPOKE LOOP ====================
            var completedCycles = 0
            var antiRepeatWarning = ""

            var localCycle = 0
            while (localCycle < dynamicMaxCycles.get()) {
                localCycle++
                if (cancelled) return
                val maxCycles = dynamicMaxCycles.get()
                val cycle = localCycle
                val displayCycle = currentStartOffset + localCycle
                val displayMaxCycles = currentStartOffset + maxCycles
                val cycleStartMs = System.currentTimeMillis()
                val baseProgress = 12 + (((localCycle - 1) * 84) / maxCycles)

                // If user clicked "+ Vòng" mid-run, dynamically extend roadmapStages so new rounds have clear goals
                while (roadmapStages.size < maxCycles) {
                    val idx = roadmapStages.size + 1
                    val phase = when {
                        idx == maxCycles -> "FINAL_QA"
                        idx % 2 == 0 -> "TEST_FIX"
                        else -> "UPGRADE_POLISH"
                    }
                    roadmapStages.add(
                        RoadmapStage(
                            stageNumber = currentStartOffset + idx,
                            phase = phase,
                            title = autoTracks[(idx - 1) % autoTracks.size],
                            acceptanceCriteria = "Code sạch, giữ nguyên tính năng cũ, tối ưu trải nghiệm & vá triệt để lỗi"
                        )
                    )
                    listener.onRoadmapUpdated(architectureBlueprint, roadmapStages.toList())
                }

                // Smart Context Reset: refresh Specialist chats every 3 rounds to prevent context bloat
                if (mode == WorkMode.NEW_PROJECT && cycle > 1 && (cycle - 1) % 3 == 0 && specialists.isNotEmpty()) {
                    listener.onPhaseChanged(
                        "VÒNG $cycle: LÀM MỚI CHUYÊN GIA",
                        baseProgress,
                        "Đang mở tab sạch cho ${specialists.size} Chuyên gia để tránh loãng ngữ cảnh (giữ nguyên TK Code)..."
                    )
                    listener.onLog("=== LÀM MỚI NGỮ CẢNH SẠCH CHO CÁC CHUYÊN GIA (VÒNG $cycle) ===")
                    coroutineScope {
                        specialists.map { sp ->
                            val cfg = prefs.getSlotConfig(sp)
                            async { bridge.openFreshNewChat(sp, cfg.url, cfg.geminiModel, cfg.webMode) }
                        }.awaitAll()
                    }
                    if (cancelled) return
                }

                val cycleCard = LoopCycleCard(
                    cycleNumber = displayCycle,
                    goal = "Đang chờ ${managerSlot.shortLabel} đánh giá & phân mảng cho ${specialists.size} Chuyên gia...",
                    specialistRoles = emptyList(),
                    stage = CycleStage.DISPATCHING
                )
                cycles.add(cycleCard)
                listener.onCyclesUpdated(cycles.toList())
                listener.onPhaseChanged(
                    "VÒNG $displayCycle/$displayMaxCycles: PHÂN VIỆC",
                    baseProgress,
                    "${managerSlot.shortLabel} đang chia việc cho các Chuyên gia..."
                )
                listener.onLog("=== VÒNG $displayCycle/$displayMaxCycles: ${managerSlot.shortLabel} PHÂN VIỆC ===")

                val currentStage = roadmapStages.getOrNull(cycle - 1) ?: RoadmapStage(
                    stageNumber = cycle,
                    phase = if (cycle == maxCycles) "FINAL_QA" else "FEATURE",
                    title = autoTracks[trackCursor % autoTracks.size],
                    acceptanceCriteria = "Code sạch, không lỗi biên dịch, giữ nguyên tính năng cũ"
                )
                val isFinalStabilizationRound = (currentStage.phase == "FINAL_QA") || (runFullCycles && maxCycles > 1 && cycle == maxCycles)
                val isPostUpgradeAudit = (currentStage.phase == "TEST_FIX") || (runFullCycles && lastRoundWasUpgrade && !isFinalStabilizationRound)
                val isPlannedUpgradeRound = (currentStage.phase == "UPGRADE_POLISH") || (runFullCycles && !isFinalStabilizationRound && !isPostUpgradeAudit && cycle > 1 && (cycle % 2 == 0))
                val roundPhaseDirective = buildString {
                    append("GIAI ĐOẠN THEO LỘ TRÌNH ($cycle/$maxCycles) [${currentStage.phase}]: ${currentStage.title}\n")
                    append("TIÊU CHÍ NGHIỆM THU BẮT BUỘC: ${currentStage.acceptanceCriteria}\n")
                    if (isFinalStabilizationRound) {
                        append("LỆNH VÒNG CUỐI: TUYỆT ĐỐI KHÔNG thêm tính năng mới rủi ro. Chỉ kiểm thử hồi quy toàn bộ ứng dụng, vá sạch mọi lỗi phát sinh và chốt bản hoàn chỉnh 100%.")
                    } else if (isPostUpgradeAudit) {
                        append("LỆNH SOI LỖI & KIỂM THỬ: Tập trung tìm và sửa dứt điểm mọi lỗi logic, trường hợp biên và lỗi phát sinh sau các giai đoạn trước.")
                    } else if (currentStage.phase == "SCAFFOLD") {
                        append("LỆNH DỰNG KHUNG NỀN: Xây dựng đầy đủ kiến trúc, cấu trúc thư mục, cấu hình build/Gradle/pubspec và khung chạy được ngay (không để hàm rỗng TODO).")
                    }
                }

                val useTurboDirectDispatch = runFullCycles &&
                    roadmapStages.isNotEmpty() &&
                    antiRepeatWarning.isBlank() &&
                    latestDiffReport?.hasTruncationRisk != true

                val parsedDispatch = if (useTurboDirectDispatch) {
                    listener.onLog("⚡ TURBO 3 CHẶNG (GĐ $cycle/$maxCycles): Bỏ qua bước chờ chia việc thừa — giao thẳng GĐ '${currentStage.title}' cho ${specialists.size} Chuyên gia chạy song song!")
                    ParsedDispatch(
                        isCompleted = false,
                        finalSummary = "",
                        cycleGoal = "GĐ $cycle [${currentStage.phaseLabelVi()}]: ${currentStage.title}",
                        humanReport = "Đội ${specialists.size} Chuyên gia đang phân tích song song GĐ $cycle (${currentStage.title}) theo tiêu chí: ${currentStage.acceptanceCriteria}.",
                        assignments = buildTurboStageAssignments(
                            specialists = specialists,
                            slotAvgLatencyMs = slotAvgLatencyMs,
                            stage = currentStage,
                            masterGoal = masterGoal,
                            architectureBlueprint = architectureBlueprint,
                            projectFileTree = latestDiffReport?.fileTreeSummary.orEmpty(),
                            deferredBacklog = deferredBacklog,
                            latestCoderData = latestCoderData,
                            cycle = cycle
                        )
                    )
                } else {
                    val dispatchPrompt = buildManagerDispatchPrompt(
                        cycle = cycle,
                        maxCycles = maxCycles,
                        mode = mode,
                        masterGoal = masterGoal,
                        projectRules = projectRules,
                        architectureBlueprint = architectureBlueprint,
                        roadmapSnapshot = formatRoadmapLines(roadmapStages, cycle),
                        deferredBacklog = deferredBacklog,
                        runFullCycles = runFullCycles,
                        roundPhaseDirective = roundPhaseDirective,
                        specialists = specialists,
                        latestCoderData = latestCoderData,
                        latestCodeFile = latestDiffReport?.diffTextFile ?: latestCodeFile,
                        latestDiffReport = latestDiffReport,
                        antiRepeatWarning = antiRepeatWarning,
                        pastSummaries = roundSummaries
                    )
                    val managerDispatchReply = bridge.sendPromptWithRetry(
                        managerSlot,
                        dispatchPrompt,
                        prefs.stableSeconds,
                        prefs.maxRetries
                    )
                    if (cancelled) return
                    parseManagerDispatch(managerDispatchReply, specialists, masterGoal, cycle)
                }
                var effectiveGoal = parsedDispatch.cycleGoal
                var effectiveHumanReport = parsedDispatch.humanReport
                var effectiveAssignments = parsedDispatch.assignments
                var roundWasUpgrade = isPlannedUpgradeRound

                if (parsedDispatch.isCompleted) {
                    if (!runFullCycles || cycle >= maxCycles) {
                        val doneText = parsedDispatch.humanReport.ifBlank { parsedDispatch.finalSummary.ifBlank { "Đã hoàn tất yêu cầu." } }
                        cycles[cycles.lastIndex] = cycleCard.copy(
                            goal = "Đã hoàn tất 100% yêu cầu!",
                            stage = CycleStage.COMPLETED,
                            humanReport = doneText
                        )
                        listener.onCyclesUpdated(cycles.toList())
                        listener.onLog("${managerSlot.shortLabel} xác nhận ĐÃ HOÀN TẤT ở vòng $cycle!")
                        roundSummaries.add("Vòng $cycle (HOÀN TẤT): $doneText")
                        report.append("## Tổng kết hoàn tất (từ ${managerSlot.shortLabel})\n\n")
                        report.append(doneText).append("\n")
                        saveProjectProgress(
                            projectId, shortTitle, masterGoal, mode,
                            completedCycles, "HOÀN TẤT",
                            doneText.take(400),
                            roundSummaries,
                            projectRules
                        )
                        break
                    } else {
                        val nextTrack = autoTracks[trackCursor % autoTracks.size]
                        trackCursor++
                        effectiveGoal = if (lastRoundWasUpgrade) {
                            "Soi lỗi sau nâng cấp & kiểm thử hồi quy vòng $cycle"
                        } else {
                            "Nâng cấp & tối ưu: $nextTrack"
                        }
                        roundWasUpgrade = !lastRoundWasUpgrade
                        effectiveHumanReport = "Nhánh cũ đã sạch lỗi; tự động chuyển sang vòng $cycle/$maxCycles: $effectiveGoal."
                        effectiveAssignments = buildFallbackAssignments(specialists, masterGoal, effectiveGoal, latestCoderData, cycle, currentStage.phase)
                        listener.onLog("CHẾ ĐỘ CHẠY ĐỦ VÒNG ($cycle/$maxCycles): Manager báo sạch lỗi nhánh cũ -> Tự động mở rộng sang: $effectiveGoal")
                    }
                }

                // Duplicate-cycle guard: in full-cycle mode, auto-pivot to next fresh track instead of stopping!
                val normGoal = effectiveGoal.lowercase(Locale.US).replace(Regex("\\s+"), " ").trim()
                if (normGoal.isNotEmpty() && !seenGoals.add(normGoal)) {
                    consecutiveRepeats++
                    listener.onLog("CẢNH BÁO: Phát hiện mục tiêu vòng $cycle trùng vòng trước (lần $consecutiveRepeats)!")
                    if (runFullCycles && cycle < maxCycles) {
                        val nextTrack = autoTracks[trackCursor % autoTracks.size]
                        trackCursor++
                        effectiveGoal = if (lastRoundWasUpgrade) {
                            "Soi lỗi phát sinh sau nâng cấp & vá triệt để (vòng $cycle)"
                        } else {
                            "Nâng cấp mới vòng $cycle: $nextTrack"
                        }
                        roundWasUpgrade = !lastRoundWasUpgrade
                        effectiveAssignments = buildFallbackAssignments(specialists, masterGoal, effectiveGoal, latestCoderData, cycle, currentStage.phase)
                        listener.onLog("Tự động xoay sang hạng mục mới (không lặp vòng cũ): $effectiveGoal")
                        antiRepeatWarning = "Vòng trước bị trùng mục tiêu nên hệ thống đã tự xoay sang hạng mục mới '$effectiveGoal'. Vòng tiếp theo hãy tiếp tục đổi sang hạng mục khác nữa."
                    } else if (consecutiveRepeats >= 2) {
                        val stopMsg = "Dừng an toàn ở vòng $cycle để tránh lặp lại cùng 1 việc cũ. Kết quả vòng trước đã được lưu đầy đủ."
                        cycles[cycles.lastIndex] = cycleCard.copy(
                            goal = "Tự dừng chống lặp vòng cũ",
                            stage = CycleStage.STOPPED,
                            humanReport = stopMsg
                        )
                        listener.onCyclesUpdated(cycles.toList())
                        roundSummaries.add("Vòng $cycle (Dừng chống lặp): $stopMsg")
                        saveProjectProgress(projectId, shortTitle, masterGoal, mode, completedCycles, "Dừng chống lặp", stopMsg, roundSummaries, projectRules)
                        break
                    } else {
                        antiRepeatWarning = "CẢNH BÁO NGHIÊM TRỌNG: Bạn vừa lặp lại đúng mục tiêu cũ '$effectiveGoal'! TUYỆT ĐỐI KHÔNG lặp lại bản cũ hay hỏi lại nữa — hãy chuyển sang hạng mục mới kế tiếp."
                    }
                } else {
                    consecutiveRepeats = 0
                    antiRepeatWarning = ""
                    trackCursor++
                }

                val goalLow = effectiveGoal.lowercase(Locale.US)
                if (goalLow.contains("nâng cấp") || goalLow.contains("tính năng mới") || goalLow.contains("tối ưu")) {
                    roundWasUpgrade = true
                }
                if (isFinalStabilizationRound || isPostUpgradeAudit) {
                    roundWasUpgrade = false
                }

                // Always engage Specialists when available (no lazy 0-specialist loops!)
                val activeAssignments = if (effectiveAssignments.isNotEmpty()) {
                    effectiveAssignments
                } else {
                    buildFallbackAssignments(specialists, masterGoal, effectiveGoal, latestCoderData, cycle, currentStage.phase)
                }

                val preferApiAudit = (currentStage.phase == "TEST_FIX" || currentStage.phase == "FINAL_QA" || latestDiffReport?.diffTextFile == null)
                val fileForSpecialists = if (preferApiAudit && latestDiffReport?.apiAuditFile != null) {
                    latestDiffReport?.apiAuditFile
                } else {
                    latestDiffReport?.diffTextFile ?: latestDiffReport?.apiAuditFile ?: latestCodeFile ?: primaryInputFile ?: imageInputFile ?: targetWebMap?.mapFile
                }
                val attachedLabel = fileForSpecialists?.name ?: ""
                cycles[cycles.lastIndex] = cycleCard.copy(
                    goal = effectiveGoal,
                    specialistRoles = activeAssignments.map { "${it.slot.shortLabel}: ${it.domainRole}" },
                    stage = CycleStage.SPECIALISTS_RUNNING,
                    attachedFileName = attachedLabel
                )
                listener.onCyclesUpdated(cycles.toList())

                listener.onPhaseChanged(
                    "VÒNG $displayCycle/$displayMaxCycles: ${activeAssignments.size} CHUYÊN GIA",
                    (baseProgress + 20 / maxCycles).coerceAtMost(95),
                    "Đang chạy song song ${activeAssignments.size} AI Chuyên gia" +
                        if (attachedLabel.isNotEmpty()) " (đính kèm $attachedLabel)..." else "..."
                )
                listener.onLog("--- Chạy SONG SONG ${activeAssignments.size}/${specialists.size} Chuyên gia ---")

                waitIfPaused("Chạy ${activeAssignments.size} Chuyên gia vòng $displayCycle")
                if (cancelled) return
                val healthyAssignments = activeAssignments.filter { it.slot !in quarantinedSlots }
                    .ifEmpty { activeAssignments }
                val specialistResults = runSpecialistsWithQuorum(
                    activeAssignments = healthyAssignments,
                    fileForSpecialists = fileForSpecialists,
                    slotAvgLatencyMs = slotAvgLatencyMs,
                    consecutiveSlotFailures = consecutiveSlotFailures,
                    quarantinedSlots = quarantinedSlots
                )
                if (cancelled) return

                cycles[cycles.lastIndex] = cycles.last().copy(stage = CycleStage.SYNTHESIZING)
                listener.onCyclesUpdated(cycles.toList())
                listener.onPhaseChanged(
                    "VÒNG $displayCycle/$displayMaxCycles: TỔNG HỢP",
                    (baseProgress + 45 / maxCycles).coerceAtMost(96),
                    "${managerSlot.shortLabel} đang tổng hợp ${specialistResults.size} báo cáo -> giao ${coderSlot.shortLabel}..."
                )
                listener.onLog("--- ${managerSlot.shortLabel} tổng hợp ${specialistResults.size} báo cáo -> giao ${coderSlot.shortLabel} ---")

                val packedSpecialistsJson = HandoffJsonPacker.packSpecialistsReport(
                    outDir = bridge.getSessionFilesDir(),
                    cycle = cycle,
                    maxCycles = maxCycles,
                    cycleGoal = effectiveGoal,
                    acceptanceCriteria = currentStage.acceptanceCriteria,
                    architectureBlueprint = architectureBlueprint,
                    projectFileTree = latestDiffReport?.fileTreeSummary.orEmpty(),
                    specialistResults = specialistResults.map { (a, txt) -> Pair(a.slot.shortLabel, Pair(a.domainRole, txt)) }
                )
                listener.onProjectsUpdated()
                val totalSpecChars = specialistResults.sumOf { it.second.length }
                val useJsonForManager = specialistResults.size >= 2 || totalSpecChars >= 2200
                val inlineSynthesisPrompt = buildManagerSynthesisPrompt(
                    cycle = cycle,
                    cycleGoal = effectiveGoal,
                    acceptanceCriteria = currentStage.acceptanceCriteria,
                    architectureBlueprint = architectureBlueprint,
                    projectFileTree = latestDiffReport?.fileTreeSummary.orEmpty(),
                    specialistResults = specialistResults
                )
                val synthesisPrompt = if (useJsonForManager) {
                    listener.onLog("[HYBRID JSON] Đã đóng gói ${specialistResults.size} báo cáo Chuyên gia (${totalSpecChars} ký tự) -> đính kèm '${packedSpecialistsJson.name}' cho ${managerSlot.shortLabel}.")
                    buildManagerFileSynthesisPrompt(
                        cycle = cycle,
                        cycleGoal = effectiveGoal,
                        acceptanceCriteria = currentStage.acceptanceCriteria,
                        jsonFileName = packedSpecialistsJson.name,
                        specialistCount = specialistResults.size
                    )
                } else {
                    inlineSynthesisPrompt
                }
                waitIfPaused("${managerSlot.shortLabel} tổng hợp vòng $displayCycle")
                if (cancelled) return
                listener.onSlotStateChanged(managerSlot, SlotRuntimeState.RUNNING)
                val rawCoderInstruction = bridge.sendPromptWithRetry(
                    managerSlot,
                    synthesisPrompt,
                    prefs.stableSeconds,
                    prefs.maxRetries,
                    attachFile = if (useJsonForManager) packedSpecialistsJson else null,
                    fallbackPromptIfAttachFails = if (useJsonForManager) inlineSynthesisPrompt else null
                )
                listener.onSlotStateChanged(
                    managerSlot,
                    if (rawCoderInstruction.length >= 45) SlotRuntimeState.DONE else SlotRuntimeState.ERROR
                )
                if (cancelled) return
                for (line in rawCoderInstruction.lines()) {
                    val t = line.trim()
                    if (t.startsWith("Hoãn sang vòng sau", ignoreCase = true) || t.startsWith("- Hoãn sang vòng sau", ignoreCase = true)) {
                        val item = t.substringAfter(":", "").trim()
                        if (item.length > 6 && deferredBacklog.none { it.equals(item, ignoreCase = true) }) {
                            deferredBacklog.add(item.take(180))
                            if (deferredBacklog.size > 6) deferredBacklog.removeAt(0)
                        }
                    }
                }
                val roundTag = "[VÒNG $cycle/$maxCycles — ${currentStage.phaseLabelVi().uppercase(Locale.ROOT)}]\n"
                val bpHeader = if (cycle == 1 && architectureBlueprint.isNotBlank()) "[KIẾN TRÚC GỐC ĐÃ CHỐT]\n${architectureBlueprint.take(650)}\n\n" else ""
                val inputHeader = if (attachedInputContextBlock.isNotBlank() && cycle <= 2) "$attachedInputContextBlock\n" else ""
                val webHeader = if (targetWebMap != null && cycle <= 2) "[BẢN ĐỒ WEB & API MỤC TIÊU — CẤM ĐOÁN MÒ ENDPOINT]\n${targetWebMap.compactSummary}\n\n" else ""
                val rulesBlock = roundTag + bpHeader + inputHeader + webHeader + if (projectRules.isNotBlank()) "[LUẬT THÉP CỦA DỰ ÁN — TUYỆT ĐỐI TUÂN THỦ]\n${projectRules.trim()}\n\n" else "" 
                val coderInstruction = appendSlotStyleDirective(coderSlot, rulesBlock + rawCoderInstruction)

                // CODER EXECUTES
                cycles[cycles.lastIndex] = cycles.last().copy(stage = CycleStage.CODING)
                listener.onCyclesUpdated(cycles.toList())
                listener.onPhaseChanged(
                    "VÒNG $displayCycle/$displayMaxCycles: LẬP TRÌNH",
                    (baseProgress + 68 / maxCycles).coerceAtMost(98),
                    "${coderSlot.shortLabel} đang thực thi code & tăng phiên bản vòng $cycle..."
                )
                listener.onLog("--- ${coderSlot.shortLabel} đang viết code vòng $cycle ---")

                val baseCoderAttach = if (cycle == 1) (imageInputFile ?: primaryInputFile ?: targetWebMap?.mapFile) else null
                val longCoderJson = if (baseCoderAttach == null) {
                    HandoffJsonPacker.packCoderTaskIfLong(
                        outDir = bridge.getSessionFilesDir(),
                        cycle = cycle,
                        maxCycles = maxCycles,
                        phaseLabel = currentStage.phaseLabelVi(),
                        cycleGoal = effectiveGoal,
                        fullInstruction = coderInstruction
                    )
                } else null
                val finalCoderAttach = longCoderJson ?: baseCoderAttach
                val finalCoderPrompt = if (longCoderJson != null) {
                    listener.onProjectsUpdated()
                    listener.onLog("[HYBRID JSON] Lệnh giao Coder dài (${coderInstruction.length} ký tự) -> đóng gói '${longCoderJson.name}' đính kèm để không cắt chữ.")
                    "[VÒNG $cycle/$maxCycles — ${currentStage.phaseLabelVi().uppercase(Locale.ROOT)}]\n" +
                        "Hãy đọc toàn bộ lệnh lập trình chi tiết trong file đính kèm '${longCoderJson.name}' và thực thi đầy đủ 100%, tuyệt đối giữ nguyên các tính năng cũ đang chạy tốt, không để hàm TODO rỗng, cuối cùng xuất file .zip hoàn chỉnh có thể tải về."
                } else {
                    coderInstruction
                }
                waitIfPaused("${coderSlot.shortLabel} viết code vòng $displayCycle")
                if (cancelled) return
                listener.onSlotStateChanged(coderSlot, SlotRuntimeState.RUNNING)
                latestCoderData = bridge.sendPromptWithRetry(
                    coderSlot,
                    finalCoderPrompt,
                    maxOf(prefs.stableSeconds, 8),
                    prefs.maxRetries,
                    attachFile = finalCoderAttach,
                    timeoutMs = 600_000L,
                    allowPromptResend = false,
                    fallbackPromptIfAttachFails = if (longCoderJson != null) coderInstruction.take(14000) else null
                )
                listener.onSlotStateChanged(
                    coderSlot,
                    if (latestCoderData.length >= 45) SlotRuntimeState.DONE else SlotRuntimeState.ERROR
                )
                if (cancelled) return

                // Auto-download any new file/ZIP produced by Coder & run 0-token local ZIP Diff!
                val rawCaptured = bridge.tryCaptureLatestFileFromReply(coderSlot, onlyLatestResponse = true)
                val existingCodeFile = latestCodeFile
                val stripTsRegex = Regex("^(?:dl_)?\\d+_")
                val isDuplicateOldZip = rawCaptured != null && existingCodeFile != null &&
                    rawCaptured != existingCodeFile &&
                    rawCaptured.length() == existingCodeFile.length() &&
                    rawCaptured.name.replace(stripTsRegex, "") == existingCodeFile.name.replace(stripTsRegex, "")
                val newlyCaptured = if (isDuplicateOldZip) {
                    listener.onLog("[WARN] Vòng $cycle: Phát hiện file '${rawCaptured?.name}' trùng y hệt bản cũ (${existingCodeFile?.name}, ${(rawCaptured?.length() ?: 0L) / 1024} KB) — bỏ qua, không lưu trùng Kho file.")
                    try { rawCaptured?.delete() } catch (_: Exception) {}
                    null
                } else {
                    rawCaptured
                }
                if (newlyCaptured != null && newlyCaptured != latestCodeFile) {
                    val outDir = newlyCaptured.parentFile ?: File(".")
                    latestDiffReport = ZipDiffAnalyzer.analyze(previousCodeZip ?: latestCodeFile, newlyCaptured, outDir, cycle)
                    previousCodeZip = latestCodeFile
                    latestCodeFile = newlyCaptured
                    listener.onLog("Đã tự tải file mới từ ${coderSlot.shortLabel}: ${newlyCaptured.name}")
                    listener.onLog("[SOI DIFF] ${latestDiffReport?.humanBadge}")
                    latestDiffReport?.warnings?.forEach { w -> listener.onLog("  ⚠️ $w") }
                    val synErrs = latestDiffReport?.syntaxErrors ?: emptyList()
                    if (synErrs.isNotEmpty()) {
                        listener.onLog("[CHẶN LỖI CÚ PHÁP] Phát hiện ${synErrs.size} lỗi tĩnh -> Đẩy trả ${coderSlot.shortLabel} vá nóng ngay!")
                        synErrs.forEach { se -> listener.onLog("  ❌ $se") }
                        val hotfixPrompt = buildString {
                            append("[CẢNH BÁO TỰ ĐỘNG TỪ BỘ KIỂM TRA CÚ PHÁP TĨNH]\n")
                            append("File ZIP vừa xuất có lỗi cú pháp sẽ gây lỗi biên dịch:\n")
                            for (se in synErrs) append("- ").append(se).append("\n")
                            append("\nHãy sửa dứt điểm ngay các lỗi trên và xuất lại file ZIP sạch (giữ nguyên mọi tính năng khác).")
                        }
                        latestCoderData = bridge.sendPromptWithRetry(coderSlot, hotfixPrompt, prefs.stableSeconds, prefs.maxRetries, allowPromptResend = false)
                        if (cancelled) return
                        val fixedZip = bridge.tryCaptureLatestFileFromReply(coderSlot, onlyLatestResponse = true)
                        if (fixedZip != null && fixedZip != latestCodeFile) {
                            latestDiffReport = ZipDiffAnalyzer.analyze(previousCodeZip, fixedZip, outDir, cycle)
                            latestCodeFile = fixedZip
                            listener.onLog("[SAU VÁ NÓNG] ${latestDiffReport?.humanBadge}")
                        }
                    }
                    val finalZipFile = latestCodeFile
                    if (finalZipFile != null && finalZipFile.exists()) {
                        val isClean = (latestDiffReport?.syntaxErrors?.isEmpty() != false)
                        listener.onZipProduced(finalZipFile, displayCycle, isClean)
                    }
                } else {
                    listener.onLog("[WARN] Vòng $cycle: Không thu được file .zip mới từ ${coderSlot.shortLabel} (file hiện tại: ${latestCodeFile?.name ?: "chưa có"} | độ dài phản hồi Coder=${latestCoderData.length} ký tự).")
                }

                val cycleElapsedSec = (System.currentTimeMillis() - cycleStartMs) / 1000L
                listener.onLog("[PHASE] Hoàn tất Vòng $displayCycle/$displayMaxCycles trong ${cycleElapsedSec}s | file=${latestCodeFile?.name ?: "chưa có"} | diff=${latestDiffReport?.humanBadge ?: "n/a"}")
                completedCycles = displayCycle
                val humanSummary = buildHumanReadableCycleSummary(
                    cycle = cycle,
                    cycleGoal = effectiveGoal,
                    parsedHumanReport = effectiveHumanReport,
                    specialistsUsed = activeAssignments.map { it.slot.shortLabel },
                    fileName = latestCodeFile?.name ?: "",
                    diffBadge = latestDiffReport?.humanBadge ?: "",
                    coderReply = latestCoderData
                )
                roundSummaries.add("Vòng $cycle: $humanSummary")

                cycles[cycles.lastIndex] = cycles.last().copy(
                    stage = CycleStage.COMPLETED,
                    humanReport = humanSummary,
                    attachedFileName = latestCodeFile?.name ?: ""
                )
                listener.onCyclesUpdated(cycles.toList())
                listener.onRoundCompleted(displayCycle, displayMaxCycles, humanSummary)

                report.append("## Vòng $cycle: $effectiveGoal\n")
                report.append("**Tóm tắt dễ hiểu:** $humanSummary\n\n")
                for ((assign, res) in specialistResults) {
                    report.append("### Phân tích ${assign.slot.shortLabel} (${assign.domainRole})\n").append(res.take(4000)).append("\n\n")
                }
                report.append("### Lệnh tổng hợp giao ${coderSlot.shortLabel}\n").append(coderInstruction.take(4000)).append("\n\n")
                report.append("### Kết quả ${coderSlot.shortLabel}\n").append(latestCoderData.take(6000)).append("\n\n")

                lastRoundWasUpgrade = roundWasUpgrade
                if (cycle - 1 in roadmapStages.indices) {
                    roadmapStages[cycle - 1] = roadmapStages[cycle - 1].copy(completed = true)
                    listener.onRoadmapUpdated(architectureBlueprint, roadmapStages.toList())
                }
                saveProjectProgress(
                    projectId, shortTitle, masterGoal, mode,
                    completedCycles, "Xong GĐ $displayCycle/$displayMaxCycles",
                    humanSummary.take(400),
                    roundSummaries,
                    projectRules,
                    architectureBlueprint,
                    formatRoadmapLines(roadmapStages, cycle + 1)
                )
            }

            if (cancelled) return

            lastReport = report.toString()
            listener.onPhaseChanged(
                "HOÀN TẤT",
                100,
                "Đã hoàn tất sau $completedCycles vòng lặp Đa-AI!"
            )
            listener.onLog("=== HOÀN TẤT QUY TRÌNH ($completedCycles VÒNG) ===")
            listener.onCompleted(lastReport, completedCycles)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (!cancelled) {
                val msg = e.message ?: "Lỗi không xác định trong quá trình điều phối."
                val frames = e.stackTrace
                    .filter { it.className.startsWith("com.dnt.aiorchestrator") }
                    .ifEmpty { e.stackTrace.take(5) }
                    .take(5)
                    .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                listener.onLog("[ERR] Ngoại lệ ${e.javaClass.simpleName}: $msg | trace=$frames")
                listener.onError(msg)
            }
        }
    }

    private suspend fun saveProjectProgress(
        id: String,
        title: String,
        masterGoal: String,
        mode: WorkMode,
        cyclesCompleted: Int,
        status: String,
        latestSummary: String,
        roundSummaries: List<String>,
        projectRules: String,
        architectureBlueprint: String = "",
        roadmapLines: List<String> = emptyList()
    ) {
        val now = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(Date())
        val currentUrls = bridge.getCurrentUrlsMap(prefs.getActiveSlots())
        projectStore.upsert(
            ProjectRecord(
                id = id,
                title = title,
                masterGoal = masterGoal,
                modeName = if (mode == WorkMode.NEW_PROJECT) "Dự án MỚI" else "Dự án CÓ SẴN",
                updatedAt = now,
                cyclesCompleted = cyclesCompleted,
                status = status,
                latestSummary = latestSummary,
                slotChatUrls = currentUrls,
                roundSummaries = roundSummaries.toList(),
                projectRules = projectRules.trim(),
                architectureBlueprint = architectureBlueprint.trim(),
                roadmapLines = roadmapLines
            )
        )
        listener.onProjectsUpdated()
    }

    private fun formatRoadmapLines(stages: List<RoadmapStage>, activeCycle: Int): List<String> {
        return stages.map { st ->
            val mark = when {
                st.completed -> "[x]"
                st.stageNumber == activeCycle -> "[>]"
                else -> "[ ]"
            }
            "$mark GĐ ${st.stageNumber} (${st.phaseLabelVi()}): ${st.title}"
        }
    }

    private fun buildMasterRoadmapPrompt(
        mode: WorkMode,
        maxCycles: Int,
        masterGoal: String,
        projectRules: String,
        latestCoderData: String
    ): String {
        val sb = StringBuilder()
        sb.append("Bạn là KIẾN TRÚC SƯ TRƯỞNG (Principal Tech Lead). Trước khi bắt tay viết code, hãy lập **Bản thiết kế kiến trúc tổng thể** và chia nhỏ dự án thành **ĐÚNG $maxCycles GIAI ĐOẠN** chạy tuần tự từ nền móng đến hoàn thiện.\n\n")
        sb.append("### Chế độ: ").append(if (mode == WorkMode.NEW_PROJECT) "TẠO DỰ ÁN MỚI TỪ ĐẦU" else "NÂNG CẤP & SỬA LỖI DỰ ÁN CÓ SẴN").append("\n")
        sb.append("### Yêu cầu của người dùng:\n").append(masterGoal.trim()).append("\n\n")
        if (projectRules.isNotBlank()) {
            sb.append("### Luật thép dự án:\n").append(projectRules.trim()).append("\n\n")
        }
        if (latestCoderData.isNotBlank()) {
            sb.append("### Hiện trạng dự án hiện có:\n").append(latestCoderData.take(4500)).append("\n\n")
        }
        sb.append("### TỰ LÊN Ý TƯỞNG KHI YÊU CẦU CHUNG CHUNG\n")
        sb.append("- Nếu yêu cầu người dùng ngắn gọn hoặc chung chung, BẮT BUỘC tự đóng vai Giám đốc Sản phẩm (Product Manager): tự chốt 1 ý tưởng app thiết thực, đặt tên app dễ hiểu, chọn sẵn 4–6 tính năng đắt giá nhất mà người dùng phổ thông thực sự cần (kể cả những tiện ích nhỏ họ chưa kịp nghĩ tới), rồi phân bổ lần lượt vào các giai đoạn bên dưới.\n")
        sb.append("- Luôn chọn giải pháp dễ dùng nhất cho người không rành tin học (chữ rõ, ít bước bấm, giao diện tiếng Việt thân thiện, có dữ liệu mẫu/hướng dẫn nhanh ngay lần đầu mở).\n\n")
        sb.append("### QUY TẮC CHIA GIAI ĐOẠN BẮT BUỘC\n")
        if (mode == WorkMode.NEW_PROJECT) {
            sb.append("- Giai đoạn 1 PHẢI là `SCAFFOLD`: Dựng khung kiến trúc hoàn chỉnh, cấu hình build, mô hình dữ liệu và màn hình chính chạy được ngay.\n")
            sb.append("- Các giai đoạn giữa: Xây từng nhóm tính năng nhỏ (`FEATURE`), xen kẽ giai đoạn kiểm thử & sửa lỗi (`TEST_FIX`) và nâng cấp giao diện/hiệu năng (`UPGRADE_POLISH`).\n")
        } else {
            sb.append("- Giai đoạn 1 PHẢI là `TEST_FIX`: Rà soát & sửa dứt điểm các lỗi nghiêm trọng đang tồn tại.\n")
            sb.append("- Các giai đoạn giữa: Xen kẽ nâng cấp từng nhóm tính năng/UI (`UPGRADE_POLISH` hoặc `FEATURE`) rồi kiểm thử & vá lỗi phát sinh (`TEST_FIX`).\n")
        }
        sb.append("- Giai đoạn cuối cùng (số $maxCycles) PHẢI là `FINAL_QA`: Không thêm tính năng rủi ro, chỉ kiểm thử hồi quy toàn diện, rà soát mọi tiêu chí và chốt bản sạch 100%.\n")
        sb.append("- Mỗi giai đoạn phải nhỏ gọn (chỉ làm 1 nhóm chức năng) và có `acceptance_criteria` rõ ràng để kiểm tra đạt/chưa đạt.\n\n")
        sb.append("Trả về DUY NHẤT 1 khối ```json đúng mẫu:\n")
        sb.append("```json\n{\n")
        sb.append("  \"architecture_blueprint\": \"Tóm tắt gọn tech stack, cấu trúc thư mục/file chính, mô hình dữ liệu và quy ước build (tối đa 120 từ)\",\n")
        sb.append("  \"stages\": [\n")
        sb.append("    {\"stage_number\": 1, \"phase\": \"SCAFFOLD\", \"title\": \"Tên giai đoạn 1\", \"acceptance_criteria\": \"Tiêu chí nghiệm thu cụ thể\"}\n")
        sb.append("  ]\n}\n```\n")
        return sb.toString()
    }

    private fun parseMasterRoadmap(
        reply: String,
        mode: WorkMode,
        maxCycles: Int,
        masterGoal: String
    ): Pair<String, List<RoadmapStage>> {
        val jsonBlockRegex = Regex("""```json\s*([\s\S]*?)\s*```""", RegexOption.IGNORE_CASE)
        val rawJson = jsonBlockRegex.find(reply)?.groupValues?.get(1)?.trim() ?: extractJsonObject(reply)
        if (!rawJson.isNullOrBlank()) {
            try {
                val obj = JSONObject(rawJson)
                val bp = obj.optString("architecture_blueprint", "").trim().take(1200)
                val arr = obj.optJSONArray("stages")
                val parsed = ArrayList<RoadmapStage>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val it = arr.optJSONObject(i) ?: continue
                        val num = parsed.size + 1
                        val phaseRaw = it.optString("phase", "FEATURE").trim().uppercase(Locale.US)
                        val phase = if (phaseRaw in setOf("SCAFFOLD", "FEATURE", "TEST_FIX", "UPGRADE_POLISH", "FINAL_QA")) phaseRaw else "FEATURE"
                        val title = it.optString("title", "Giai đoạn $num").trim()
                        val criteria = it.optString("acceptance_criteria", "Hoàn thiện sạch, không lỗi biên dịch, giữ nguyên tính năng cũ").trim()
                        if (title.isNotEmpty() && parsed.size < maxCycles) {
                            parsed.add(RoadmapStage(num, phase, title, criteria, false))
                        }
                    }
                }
                if (parsed.isNotEmpty()) {
                    val defaults = buildDefaultRoadmap(mode, maxCycles, masterGoal)
                    while (parsed.size < maxCycles) {
                        val idx = parsed.size
                        parsed.add(defaults[idx].copy(stageNumber = idx + 1))
                    }
                    if (maxCycles > 1 && parsed.last().phase != "FINAL_QA") {
                        val lastIdx = parsed.lastIndex
                        parsed[lastIdx] = parsed[lastIdx].copy(phase = "FINAL_QA")
                    }
                    return Pair(bp, parsed)
                }
            } catch (_: Exception) {
                // Fallback below
            }
        }
        return Pair("Kiến trúc chuẩn hóa theo yêu cầu: ${masterGoal.take(180)}", buildDefaultRoadmap(mode, maxCycles, masterGoal))
    }

    private fun buildDefaultRoadmap(mode: WorkMode, maxCycles: Int, masterGoal: String): List<RoadmapStage> {
        val list = ArrayList<RoadmapStage>()
        for (i in 1..maxCycles) {
            val st = when {
                i == maxCycles && maxCycles > 1 -> RoadmapStage(
                    i, "FINAL_QA",
                    "Kiểm thử hồi quy toàn diện & Chốt bản sạch 100%",
                    "Không còn lỗi biên dịch/stub TODO, mọi tính năng hoạt động ổn định"
                )
                i == 1 && mode == WorkMode.NEW_PROJECT -> RoadmapStage(
                    i, "SCAFFOLD",
                    "Thiết kế kiến trúc, dựng khung dự án & lõi dữ liệu chạy được ngay",
                    "Đủ cấu trúc thư mục, cấu hình build chuẩn, màn hình chính mở được"
                )
                i == 1 -> RoadmapStage(
                    i, "TEST_FIX",
                    "Rà soát toàn bộ mã nguồn & vá các lỗi nghiêm trọng hiện có",
                    "Sửa dứt điểm lỗi logic/dữ liệu chính, không làm hỏng tính năng cũ"
                )
                i % 3 == 0 -> RoadmapStage(
                    i, "TEST_FIX",
                    "Kiểm thử lỗi biên & vá lỗi phát sinh sau các vòng nâng cấp",
                    "Xử lý sạch trường hợp null/rỗng/mạng lỗi, giữ nguyên tính năng cũ"
                )
                i % 2 == 0 -> RoadmapStage(
                    i, "FEATURE",
                    "Xây dựng & hoàn thiện nhóm tính năng cốt lõi (${masterGoal.take(45)})",
                    "Tính năng chạy hoàn chỉnh, không hàm rỗng TODO, có phản hồi rõ ràng"
                )
                else -> RoadmapStage(
                    i, "UPGRADE_POLISH",
                    "Nâng cấp giao diện 1 tay, tối ưu hiệu năng & tiện ích người dùng",
                    "Bố cục gọn đẹp, cuộn mượt, chạy ổn định không rò rỉ bộ nhớ"
                )
            }
            list.add(st)
        }
        return list
    }

    private fun appendSlotStyleDirective(slot: AiSlot, basePrompt: String): String {
        val cfg = prefs.getSlotConfig(slot)
        val sb = StringBuilder(basePrompt.trim())
        sb.append("\n\n---\n[CẤU HÌNH MẶC ĐỊNH CHO ${slot.shortLabel}]\n")
        sb.append("- ").append(cfg.workStyle.directiveVi).append("\n")
        if (cfg.customNote.isNotBlank()) {
            sb.append("- Lưu ý riêng: ").append(cfg.customNote).append("\n")
        }
        sb.append("- QUY TẮC BẮT BUỘC: KHÔNG hỏi ngược lại người dùng để xin xác nhận. Tự ra quyết định kỹ thuật tốt nhất, thực thi trực tiếp và ghi rõ phần nào đã sửa, có ảnh hưởng gì tính năng cũ không.")
        return sb.toString()
    }

    private fun buildAutoSummaryPrompt(requestZipExport: Boolean = false): String {
        val zipClause = if (requestZipExport) {
            "\n4. ĐÍNH KÈM / XUẤT LUÔN FILE .ZIP MÃ NGUỒN PHIÊN BẢN MỚI NHẤT HIỆN TẠI để hệ thống đồng bộ cho đội Chuyên gia kiểm tra. (Nếu sandbox phiên cũ đã hết hạn không còn tệp để nén lại, hãy ghi rõ và liệt kê đầy đủ cây thư mục + tên các file/hàm chính.)"
        } else {
            ""
        }
        return """
Hãy tóm tắt ngắn gọn, rõ ràng hiện trạng DỰ ÁN ĐANG LÀM DỞ trong cuộc trò chuyện này bằng tiếng Việt dễ hiểu:
1. Phiên bản hiện tại mới nhất là bản nào?
2. Những tính năng/màn hình nào đã hoàn thiện ổn định (KHÔNG ĐƯỢC làm hỏng)?
3. Những lỗi hoặc việc nào còn dang dở cần làm tiếp?$zipClause
(Không hỏi ngược lại người dùng. Trả lời thẳng trọng tâm.)
        """.trimIndent()
    }

    private data class ParsedDispatch(
        val isCompleted: Boolean,
        val finalSummary: String,
        val cycleGoal: String,
        val humanReport: String,
        val assignments: List<SpecialistAssignment>
    )

    private fun buildManagerDispatchPrompt(
        cycle: Int,
        maxCycles: Int,
        mode: WorkMode,
        masterGoal: String,
        projectRules: String,
        architectureBlueprint: String,
        roadmapSnapshot: List<String>,
        deferredBacklog: List<String>,
        runFullCycles: Boolean,
        roundPhaseDirective: String,
        specialists: List<AiSlot>,
        latestCoderData: String,
        latestCodeFile: File?,
        latestDiffReport: ZipDiffReport?,
        antiRepeatWarning: String,
        pastSummaries: List<String>
    ): String {
        val rosterDesc = specialists.joinToString("\n") { s ->
            val cfg = prefs.getSlotConfig(s)
            val extra = if (cfg.customNote.isNotBlank()) " | Ghi chú: ${cfg.customNote}" else ""
            "- ${s.shortLabel}: ${cfg.workStyle.labelVi}$extra"
        }
        val sb = StringBuilder()

        if (cycle == 1) {
            val mgrCfg = prefs.getSlotConfig(prefs.getManagerSlot())
            sb.append("Bạn là TÀI KHOẢN TỔNG HỢP & ĐIỀU PHỐI (Tech Lead) của đội Đa-AI.\n")
            sb.append("Phong cách của bạn: ").append(mgrCfg.workStyle.directiveVi).append("\n")
            sb.append("\nĐội của bạn gồm:\n")
            sb.append("- 1 TK Chuyên Lập trình (${prefs.getCoderSlot().shortLabel}).\n")
            sb.append("- ${specialists.size} TK Chuyên gia phân tích:\n$rosterDesc\n\n")
            sb.append("### Yêu cầu tổng (${if (mode == WorkMode.NEW_PROJECT) "Dự án MỚI" else "Dự án CÓ SẴN"})\n")
            sb.append(masterGoal.trim()).append("\n\n")
            if (latestCoderData.isNotBlank()) {
                sb.append("### Hiện trạng dự án hiện có (từ ${prefs.getCoderSlot().shortLabel})\n")
                sb.append(latestCoderData.take(6000)).append("\n\n")
            }
        } else {
            sb.append("=== KẾT QUẢ MỚI NHẤT TỪ ${prefs.getCoderSlot().shortLabel} SAU VÒNG ${cycle - 1} ===\n")
            sb.append(latestCoderData.take(8500)).append("\n\n")
            if (pastSummaries.isNotEmpty()) {
                sb.append("### Các vòng ĐÃ LÀM XONG (TUYỆT ĐỐI KHÔNG lặp lại):\n")
                for (ps in pastSummaries.takeLast(5)) {
                    sb.append("- ").append(ps).append("\n")
                }
                sb.append("\n")
            }
            sb.append("Đội Chuyên gia sẵn sàng:\n$rosterDesc\n\n")
        }

        if (architectureBlueprint.isNotBlank()) {
            sb.append("### KIẾN TRÚC TỔNG THỂ ĐÃ CHỐT (BẮT BUỘC BÁM SÁT)\n")
            sb.append(architectureBlueprint.take(900)).append("\n\n")
        }
        if (roadmapSnapshot.isNotEmpty()) {
            sb.append("### LỘ TRÌNH CÁC GIAI ĐOẠN CỦA DỰ ÁN\n")
            for (rm in roadmapSnapshot) sb.append(rm).append("\n")
            sb.append("\n")
        }
        if (deferredBacklog.isNotEmpty()) {
            sb.append("### KHO Ý TƯỞNG/VIỆC HOÃN TỪ CÁC VÒNG TRƯỚC (Cân nhắc xử lý nếu khớp giai đoạn)\n")
            for (db in deferredBacklog) sb.append("- ").append(db).append("\n")
            sb.append("\n")
        }
        if (projectRules.isNotBlank()) {
            sb.append("### LUẬT THÉP CỦA DỰ ÁN (TUYỆT ĐỐI KHÔNG VI PHẠM)\n")
            sb.append(projectRules.trim()).append("\n\n")
        }
        if (antiRepeatWarning.isNotBlank()) {
            sb.append("⚠️ ").append(antiRepeatWarning).append("\n\n")
        }

        if (roundPhaseDirective.isNotBlank()) {
            sb.append("### ĐỊNH HƯỚNG PHA CỦA VÒNG NÀY\n")
            sb.append(roundPhaseDirective).append("\n\n")
        }
        sb.append("### QUY TẮC BẮT BUỘC\n")
        if (runFullCycles && cycle < maxCycles) {
            sb.append("1. CHẾ ĐỘ CHẠY ĐỦ $maxCycles VÒNG ĐANG BẬT (hiện tại vòng $cycle/$maxCycles): TUYỆT ĐỐI KHÔNG trả về status = \"COMPLETED\" sớm! Nếu hết lỗi thì tự chuyển sang nâng cấp giá trị mới, sau nâng cấp thì soi & sửa lỗi phát sinh. Mỗi vòng PHẢI tăng phiên bản (+1).\n")
        } else {
            sb.append("1. KHÔNG BAO GIỜ chỉ hỏi lại người dùng hay lặp lại mục tiêu/phiên bản của vòng trước. Mỗi vòng mới PHẢI tăng phiên bản (+1) hoặc chốt status = \"COMPLETED\" nếu đã đủ tốt.\n")
        }
        sb.append("2. PHẢI huy động ít nhất 2 Chuyên gia (hoặc toàn bộ ${specialists.size} Chuyên gia) chia mảng khác nhau: (a) Logic/Kiến trúc, (b) Giao diện & trải nghiệm người dùng, (c) Soi lỗi biên & kiểm tra hồi quy xem có làm hỏng tính năng cũ không.\n")
        sb.append("3. LUÔN điền trường `user_report` bằng tiếng Việt bình dân, ngắn gọn (2-3 câu) giải thích cho chủ máy: vòng này sửa gì thực tế và có làm hỏng chức năng cũ nào không.\n")
        if (latestCodeFile != null) {
            sb.append("4. Hệ thống đã tự chuẩn bị file phân tích: **${latestCodeFile.name}** và tự đính kèm gửi thẳng cho các Chuyên gia.\n")
        }
        if (latestDiffReport != null) {
            sb.append("5. KẾT QUẢ SOI DIFF THỰC TẾ: ").append(latestDiffReport.humanBadge).append("\n")
            if (latestDiffReport.hasTruncationRisk) {
                sb.append("⚠️ PHÁT HIỆN CẢNH BÁO CẮT/MẤT CODE CŨ (VETO): ").append(latestDiffReport.warnings.joinToString("; ")).append(" -> BẮT BUỘC ưu tiên yêu cầu Chuyên gia QA và Coder kiểm tra, khôi phục phần bị thiếu ngay!\n")
            }
        }
        sb.append("\n### ĐỊNH DẠNG JSON BẮT BUỘC\n")
        sb.append("Trả về DUY NHẤT một khối ```json đúng mẫu:\n")
        sb.append("```json\n")
        sb.append("{\n")
        sb.append("  \"status\": \"CONTINUE\",\n")
        sb.append("  \"cycle_goal\": \"Mục tiêu MỚI của vòng $cycle (khác hoàn toàn các vòng trước)\",\n")
        sb.append("  \"user_report\": \"Giải thích dễ hiểu cho chủ máy: sửa gì và đánh giá an toàn (có hỏng gì cũ không)\",\n")
        sb.append("  \"final_summary\": \"Chỉ điền khi status là COMPLETED\",\n")
        sb.append("  \"assignments\": [\n")
        for (idx in specialists.indices) {
            val sp = specialists[idx]
            val comma = if (idx < specialists.lastIndex) "," else ""
            sb.append("    {\"slot\": \"${sp.shortLabel}\", \"role\": \"Mảng chuyên môn riêng\", \"attach_latest_file\": true, \"prompt\": \"Yêu cầu cụ thể cho ${sp.shortLabel}\"}$comma\n")
        }
        sb.append("  ]\n")
        sb.append("}\n")
        sb.append("```\n")
        return sb.toString()
    }

    private fun buildManagerFileSynthesisPrompt(
        cycle: Int,
        cycleGoal: String,
        acceptanceCriteria: String,
        jsonFileName: String,
        specialistCount: Int
    ): String {
        return buildString {
            append("Mình đã đính kèm file '$jsonFileName' chứa đầy đủ báo cáo Vòng $cycle ($cycleGoal) từ $specialistCount AI Chuyên gia (kèm kiến trúc gốc & cây thư mục dự án).\n")
            if (acceptanceCriteria.isNotBlank()) {
                append("Tiêu chí nghiệm thu bắt buộc của vòng này: $acceptanceCriteria\n")
            }
            append("\nNHIỆM VỤ PHỄU TỔNG HỢP (RẤT QUAN TRỌNG):\n")
            append("1. Đọc toàn bộ file '$jsonFileName', tự lọc trùng ý kiến và tự phân xử xung đột giữa các Chuyên gia.\n")
            append("2. CHỈ CHỌN ĐÚNG 1-2 hạng mục quan trọng nhất, ăn khớp nhau để giao cho AI Lập trình làm gọn trong Vòng $cycle (các ý còn lại ghi 1 dòng 'Hoãn sang vòng sau: ...').\n")
            append("3. Viết lệnh giao việc CỰC KỲ NGẮN GỌN (~180-250 chữ), nêu rõ tên file thật cần sửa/tạo, yêu cầu giữ nguyên 100% tính năng cũ, không để hàm TODO rỗng.\n")
            append("4. QUY TẮC HỘP ĐEN WEB API: Bắt buộc nhắc Coder không nuốt lỗi trong catch trả danh sách rỗng; luôn hiện rõ tên API + mã lỗi HTTP/thông điệp lỗi nếu có tương tác mạng.\n")
            append("5. Cuối lệnh BẮT BUỘC yêu cầu Coder đóng gói và cung cấp link tải file .zip hoàn chỉnh của toàn bộ dự án.\n")
        }
    }

    private fun buildManagerSynthesisPrompt(
        cycle: Int,
        cycleGoal: String,
        acceptanceCriteria: String,
        architectureBlueprint: String,
        projectFileTree: String,
        specialistResults: List<Pair<SpecialistAssignment, String>>
    ): String {
        val perReportCap = if (specialistResults.isEmpty()) 4000 else (16_000 / specialistResults.size).coerceIn(1800, 4500)
        val sb = StringBuilder()
        sb.append("Dưới đây là kết quả phân tích Vòng $cycle ($cycleGoal) từ ${specialistResults.size} AI Chuyên gia chạy song song:\n\n")
        if (projectFileTree.isNotBlank()) {
            sb.append("### CÂY THƯ MỤC CODE THỰC TẾ (Bắt buộc gọi đúng tên file thật bên dưới)\n")
            sb.append(projectFileTree.take(1800)).append("\n\n")
        }
        for ((assign, reply) in specialistResults) {
            sb.append("### Báo cáo của ${assign.slot.shortLabel} (${assign.domainRole})\n")
            sb.append(reply.take(perReportCap)).append("\n\n")
        }
        sb.append("### NHIỆM VỤ CỦA BẠN (PHỄU LỌC TỔNG HỢP -> GIAO 1 VIỆC GỌN CHO CODER)\n")
        sb.append("TUYỆT ĐỐI KHÔNG bê nguyên 3–4 báo cáo của các Chuyên gia nhồi chung vào 1 tin nhắn! Hãy đóng vai Tech Lead lọc thật chặt và viết **MỘT LỆNH DUY NHẤT, NGẮN GỌN (tối đa ~250 từ)** gửi cho Tài khoản Lập trình:\n")
        sb.append("1. **Lọc trùng & xử lý mâu thuẫn:** Nếu các Chuyên gia góp ý trái ngược nhau, tự chốt 1 phương án an toàn nhất.\n")
        sb.append("2. **Giới hạn phạm vi (Scope Cap) & Tiêu chí nghiệm thu:** Bám sát tiêu chí đạt của giai đoạn (`$acceptanceCriteria`), CHỈ chọn **1 đến tối đa 2 đầu việc quan trọng nhất, cùng 1 nhóm chức năng** để Coder làm dứt điểm (KHÔNG để hàm rỗng TODO/placeholder). Nếu có ý tưởng hay cần để sau, ghi đúng 1 dòng cuối: `Hoãn sang vòng sau: <tên ngắn gọn>`.\n")
        if (architectureBlueprint.isNotBlank()) sb.append("   - Giữ đúng kiến trúc gốc: ").append(architectureBlueprint.take(300)).append("\n")
        sb.append("3. **Chỉ rõ phạm vi sửa & Xuất file ZIP:** Nêu rõ cần sửa file/màn hình nào, giữ nguyên 100% tính năng cũ đang chạy tốt, TĂNG PHIÊN BẢN lên +1, không hỏi lại người dùng, và **BẮT BUỘC xuất file .zip dự án hoàn chỉnh để tải về** ở cuối phản hồi.\n")
        sb.append("4. **Hộp đen báo lỗi Web API (nếu dự án gọi API web):** Không được nuốt lỗi `catch` im lặng trả list rỗng — bắt buộc hiện rõ tên API + mã lỗi HTTP/thông điệp lỗi để người dùng dễ chép gửi sửa nếu server web thay đổi.\n")
        sb.append("5. Yêu cầu Coder cuối phản hồi tóm tắt 3 dòng dễ hiểu: (1) Đã sửa gì, (2) Có ảnh hưởng tính năng cũ không, (3) Phiên bản mới là bao nhiêu.")
        return sb.toString()
    }

    private suspend fun runSpecialistsWithQuorum(
        activeAssignments: List<SpecialistAssignment>,
        fileForSpecialists: File?,
        slotAvgLatencyMs: MutableMap<AiSlot, Long>,
        consecutiveSlotFailures: MutableMap<AiSlot, Int>,
        quarantinedSlots: MutableSet<AiSlot>
    ): List<Pair<SpecialistAssignment, String>> = coroutineScope {
        if (activeAssignments.isEmpty()) return@coroutineScope emptyList()
        val doneCount = AtomicInteger(0)
        val quorumTarget = if (activeAssignments.size >= 3) activeAssignments.size - 1 else activeAssignments.size

        val jobs = activeAssignments.map { assign ->
            val job = async {
                val startMs = System.currentTimeMillis()
                val candidateFile = if (assign.attachLatestFile && fileForSpecialists != null && fileForSpecialists.exists()) {
                    fileForSpecialists
                } else {
                    null
                }
                val isSmallTextFile = candidateFile != null &&
                    candidateFile.length() in 1L..8_192L &&
                    (candidateFile.name.endsWith(".txt", true) ||
                        candidateFile.name.endsWith(".md", true) ||
                        candidateFile.name.endsWith(".json", true) ||
                        candidateFile.name.endsWith(".log", true) ||
                        candidateFile.name.endsWith(".csv", true))
                val fileToSend = if (isSmallTextFile) null else candidateFile
                val inlineFileBlock = if (isSmallTextFile && candidateFile != null) {
                    try {
                        val content = candidateFile.readText(StandardCharsets.UTF_8).trim().take(3500)
                        if (content.isNotBlank()) "\n\n### NỘI DUNG TỆP PHÂN TÍCH (${candidateFile.name})\n$content" else ""
                    } catch (_: Exception) {
                        ""
                    }
                } else {
                    ""
                }
                listener.onLog(
                    "  -> Gửi ${assign.slot.shortLabel} [${assign.domainRole}]" +
                        when {
                            fileToSend != null -> " + file ${fileToSend.name}"
                            inlineFileBlock.isNotBlank() && candidateFile != null -> " + nhúng trực tiếp ${candidateFile.name}"
                            else -> " (tải nhẹ)"
                        }
                )
                listener.onSlotStateChanged(assign.slot, SlotRuntimeState.RUNNING)
                val styledPrompt = appendSlotStyleDirective(assign.slot, assign.prompt + inlineFileBlock)
                val reply = bridge.sendPromptWithRetry(
                    assign.slot,
                    styledPrompt,
                    prefs.stableSeconds,
                    prefs.maxRetries,
                    attachFile = fileToSend
                )
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1000L)
                val prev = slotAvgLatencyMs[assign.slot]
                slotAvgLatencyMs[assign.slot] = if (prev == null) elapsed else (prev + elapsed) / 2
                doneCount.incrementAndGet()
                val isBadReply = reply.trim().length < 45 || isQuotaOrAuthError(reply)
                if (isBadReply) {
                    val failStreak = (consecutiveSlotFailures[assign.slot] ?: 0) + 1
                    consecutiveSlotFailures[assign.slot] = failStreak
                    if (isQuotaOrAuthError(reply) || failStreak >= 2) {
                        quarantinedSlots.add(assign.slot)
                        listener.onSlotStateChanged(assign.slot, SlotRuntimeState.QUARANTINED)
                        listener.onLog("[QUOTA GUARD] Tạm cách ly ${assign.slot.shortLabel} (lỗi liên tiếp $failStreak lần hoặc hết lượt) để các vòng sau không chờ vô ích.")
                    } else {
                        listener.onSlotStateChanged(assign.slot, SlotRuntimeState.ERROR)
                    }
                } else {
                    consecutiveSlotFailures[assign.slot] = 0
                    listener.onSlotStateChanged(assign.slot, SlotRuntimeState.DONE)
                }
                listener.onLog("  <- ${assign.slot.shortLabel} xong trong ${elapsed / 1000}s (${reply.length} ký tự)")
                Pair(assign, reply)
            }
            Pair(assign, job)
        }

        // Wait until quorum is reached, then allow at most 30s grace period for stragglers!
        var quorumReachedTs = 0L
        while (!cancelled) {
            val finished = jobs.count { it.second.isCompleted }
            if (finished >= jobs.size) break
            if (finished >= quorumTarget) {
                if (quorumReachedTs == 0L) {
                    quorumReachedTs = System.currentTimeMillis()
                    listener.onLog("[QUORUM] Đã có $finished/${jobs.size} Chuyên gia xong — chờ tối đa 30s cho con chậm nhất...")
                } else if (System.currentTimeMillis() - quorumReachedTs >= 30_000L) {
                    listener.onLog("[QUORUM] Quá 30s chờ con chậm nhất -> Tự thu kết quả hiện có để không kéo chậm cả vòng!")
                    break
                }
            }
            delay(1000L)
        }

        val results = ArrayList<Pair<SpecialistAssignment, String>>()
        for ((assign, job) in jobs) {
            if (job.isCompleted && !job.isCancelled) {
                try {
                    results.add(job.await())
                } catch (_: Exception) {}
            } else {
                job.cancel()
                val partial = bridge.captureLatestTextNow(assign.slot)
                // Penalize straggler latency so next round automatically lightens its load
                slotAvgLatencyMs[assign.slot] = ((slotAvgLatencyMs[assign.slot] ?: 35_000L) + 45_000L).coerceAtMost(180_000L)
                if (partial.length >= 40) {
                    listener.onLog("  ~ Thu được bản nháp ${partial.length} ký tự từ ${assign.slot.shortLabel} (sẽ tự giảm tải vòng sau).")
                    results.add(Pair(assign, partial))
                } else {
                    listener.onLog("  ~ Bỏ qua ${assign.slot.shortLabel} do phản hồi quá chậm (sẽ tự giảm tải vòng sau).")
                }
            }
        }
        results
    }

    private fun getSpecialistRolesForPhase(stagePhase: String): List<String> {
        return when (stagePhase) {
            "TEST_FIX", "FINAL_QA" -> listOf(
                "QA Soi lỗi Logic lõi & Luồng trạng thái",
                "QA Soi lỗi Dữ liệu, Lưu trữ & Đồng bộ",
                "QA Soi lỗi UI, Cuộn màn hình & Thao tác 1 tay",
                "QA Kiểm thử Hồi quy & Chống mất tính năng cũ",
                "QA Soi lỗi Biên (null, rỗng, mất mạng, xoay màn hình)",
                "Kỹ sư Rà soát Build, Gradle/Manifest & Import thừa",
                "Kỹ sư Kiểm tra Rò rỉ bộ nhớ, Chạy nền & Pin",
                "Kỹ sư Bảo mật, Quyền truy cập & Xử lý ngoại lệ",
                "Kỹ sư Kiểm tra Tương thích màn hình & Đa thiết bị",
                "Kiến trúc sư Nghiệm thu nhanh theo Tiêu chí đạt"
            )
            "UPGRADE_POLISH" -> listOf(
                "Kỹ sư Tối ưu Hiệu năng & Tốc độ phản hồi",
                "Thiết kế UI/UX Hiện đại & Thao tác 1 tay",
                "QA Kiểm tra An toàn & Hồi quy sau nâng cấp",
                "Kỹ sư Tối ưu Kiến trúc & Dọn code sạch",
                "Chuyên gia Tự động hóa & Tiện ích thông minh",
                "Kỹ sư Tối ưu Chạy nền, Pin & Bộ nhớ",
                "QA Soi lỗi Biên & Trường hợp mạng chập chờn",
                "Kỹ sư Thông báo, Phản hồi trạng thái & Loading",
                "Kỹ sư Tương thích & Cấu hình Build sạch",
                "Kiểm duyệt nhanh Tiêu chí nâng cấp"
            )
            else -> listOf(
                "Kiến trúc sư Hệ thống & Cấu trúc Module",
                "Kỹ sư Mô hình dữ liệu & Lưu trữ bền vững",
                "Kỹ sư Logic nghiệp vụ chính",
                "Thiết kế UI/UX Hiện đại & Thao tác 1 tay",
                "QA Soi lỗi Biên & Chống hỏng tính năng cũ",
                "Kỹ sư API, Mạng & Xử lý ngoại lệ",
                "Kỹ sư Hiệu năng, Bộ nhớ & Chạy nền",
                "Kỹ sư Bảo mật & Quyền hệ thống",
                "Kỹ sư Cấu hình Build, Tài nguyên & Tương thích",
                "QA Nghiệm thu nhanh Tiêu chí giai đoạn"
            )
        }
    }

    private fun buildTurboStageAssignments(
        specialists: List<AiSlot>,
        slotAvgLatencyMs: Map<AiSlot, Long>,
        stage: RoadmapStage,
        masterGoal: String,
        architectureBlueprint: String,
        projectFileTree: String,
        deferredBacklog: List<String>,
        latestCoderData: String,
        cycle: Int
    ): List<SpecialistAssignment> {
        val roles = getSpecialistRolesForPhase(stage.phase)
        // Adaptive Load Balancing: fastest slots get heavy roles + file attachment; slowest slots get lighter focused roles!
        val orderedSlots = if (slotAvgLatencyMs.isNotEmpty()) {
            specialists.sortedBy { slotAvgLatencyMs[it] ?: 25_000L }
        } else {
            specialists
        }
        val fastestMs = orderedSlots.firstOrNull()?.let { slotAvgLatencyMs[it] } ?: 25_000L
        if (slotAvgLatencyMs.isNotEmpty() && orderedSlots.size >= 3) {
            val fast = orderedSlots.first()
            val slow = orderedSlots.last()
            listener.onLog(
                "[CÂN TẢI] Nhanh nhất: ${fast.shortLabel} (~${(slotAvgLatencyMs[fast] ?: 25000L) / 1000}s) nhận mảng nặng | " +
                    "Chậm nhất: ${slow.shortLabel} (~${(slotAvgLatencyMs[slow] ?: 25000L) / 1000}s) tự giảm tải nhẹ."
            )
        }

        return orderedSlots.mapIndexed { idx, slot ->
            val role = roles[idx % roles.size]
            val slotMs = slotAvgLatencyMs[slot] ?: 25_000L
            val isLightLoad = orderedSlots.size >= 3 && (idx >= orderedSlots.size - 1) && (slotMs > (fastestMs * 1.3).toLong() || slotMs >= 45_000L)
            val bulletLimit = if (isLightLoad) 3 else 5
            val prompt = buildString {
                append("VÒNG $cycle — GIAI ĐOẠN ${stage.stageNumber} [${stage.phase}]: ${stage.title}\n")
                append("VAI TRÒ RIÊNG CỦA BẠN: $role${if (isLightLoad) " (Chế độ phản hồi nhanh, gọn)" else ""}\n")
                append("TIÊU CHÍ NGHIỆM THU: ${stage.acceptanceCriteria}\n")
                append("YÊU CẦU TỔNG DỰ ÁN: ${masterGoal.take(if (isLightLoad) 350 else 600)}\n\n")
                if (architectureBlueprint.isNotBlank() && !isLightLoad) {
                    append("### Kiến trúc gốc đã chốt\n").append(architectureBlueprint.take(600)).append("\n\n")
                }
                if (projectFileTree.isNotBlank()) {
                    append("### Cây thư mục file code THỰC TẾ (chỉ đích danh đúng tên file bên dưới)\n")
                    append(projectFileTree.take(if (isLightLoad) 700 else 1500)).append("\n\n")
                }
                if (deferredBacklog.isNotEmpty() && idx == 0) {
                    append("### Việc hoãn từ vòng trước (nếu khớp giai đoạn này thì gộp xử lý)\n")
                    for (db in deferredBacklog.take(4)) append("- ").append(db).append("\n")
                    append("\n")
                }
                if (latestCoderData.isNotBlank()) {
                    append("### Tóm tắt mới nhất từ Coder\n").append(latestCoderData.take(if (isLightLoad) 1000 else 2200)).append("\n\n")
                }
                append("NHIỆM VỤ: Phân tích sắc bén đúng mảng [$role] (tối đa $bulletLimit gạch đầu dòng cụ thể kèm tên file/hàm thực tế). Không viết dài dòng, không hỏi lại người dùng.")
            }
            SpecialistAssignment(slot = slot, domainRole = role, prompt = prompt, attachLatestFile = !isLightLoad)
        }
    }

    private fun buildFallbackAssignments(
        specialists: List<AiSlot>,
        masterGoal: String,
        cycleGoal: String,
        latestCoderData: String,
        cycle: Int,
        stagePhase: String = "FEATURE"
    ): List<SpecialistAssignment> {
        val defaultRoles = getSpecialistRolesForPhase(stagePhase)
        return specialists.mapIndexed { idx, slot ->
            val role = defaultRoles[idx % defaultRoles.size]
            SpecialistAssignment(
                slot = slot,
                domainRole = role,
                prompt = "Vòng $cycle — Vai trò: $role.\nMục tiêu vòng này: $cycleGoal\nYêu cầu dự án: $masterGoal\n" +
                    (if (latestCoderData.isNotBlank()) "Kết quả hiện tại của Coder:\n${latestCoderData.take(3000)}\n" else "") +
                    "Hãy phân tích đúng mảng $role, chỉ ra lỗi cụ thể cần sửa và đảm bảo không làm hỏng chức năng cũ.",
                attachLatestFile = true
            )
        }
    }

    private fun buildHumanReadableCycleSummary(
        cycle: Int,
        cycleGoal: String,
        parsedHumanReport: String,
        specialistsUsed: List<String>,
        fileName: String,
        diffBadge: String,
        coderReply: String
    ): String {
        val sb = StringBuilder()
        sb.append("🎯 ").append(cycleGoal.take(90))
        if (fileName.isNotBlank()) {
            sb.append("\n📦 File: ").append(fileName)
        } else {
            sb.append("\n⚠️ Chưa có file ZIP mới ở vòng này")
        }
        if (diffBadge.isNotBlank()) {
            sb.append("\n🔍 ").append(diffBadge.take(120))
        }
        val cleanReply = coderReply
            .replace(Regex("[#*`]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleanReply.length >= 20) {
            sb.append("\n💻 KQ Coder: ").append(cleanReply.take(180))
            if (cleanReply.length > 180) sb.append("...")
        } else if (parsedHumanReport.isNotBlank() && !parsedHumanReport.contains("đang phân tích song song", ignoreCase = true)) {
            sb.append("\n📝 ").append(parsedHumanReport.take(160))
        }
        if (specialistsUsed.isNotEmpty()) {
            sb.append("\n👥 Đã phối hợp: ").append(specialistsUsed.joinToString(", "))
        }
        return sb.toString().trim()
    }

    private fun parseManagerDispatch(
        reply: String,
        specialists: List<AiSlot>,
        masterGoal: String,
        cycle: Int
    ): ParsedDispatch {
        val jsonBlockRegex = Regex("""```json\s*([\s\S]*?)\s*```""", RegexOption.IGNORE_CASE)
        val rawJson = jsonBlockRegex.find(reply)?.groupValues?.get(1)?.trim()
            ?: extractJsonObject(reply)

        if (!rawJson.isNullOrBlank()) {
            try {
                val obj = JSONObject(rawJson)
                val status = obj.optString("status", "CONTINUE").trim().uppercase(Locale.US)
                val finalSummary = obj.optString("final_summary", "").trim()
                val humanReport = obj.optString("user_report", "").trim()
                if (status == "COMPLETED" || status == "DONE") {
                    return ParsedDispatch(true, finalSummary, "Hoàn tất", humanReport, emptyList())
                }
                val cycleGoal = obj.optString("cycle_goal", "Nâng cấp & kiểm tra vòng $cycle").trim()
                val arr: JSONArray? = obj.optJSONArray("assignments")
                val parsedAssigns = ArrayList<SpecialistAssignment>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val slotStr = item.optString("slot", "").trim()
                        val matchedSlot = specialists.firstOrNull {
                            it.shortLabel.equals(slotStr, ignoreCase = true)
                        } ?: specialists[i % specialists.size]
                        val role = item.optString("role", "Chuyên gia phân tích").trim()
                        val prompt = item.optString("prompt", "").trim()
                        val attachFile = item.optBoolean("attach_latest_file", true)
                        if (prompt.isNotEmpty() && parsedAssigns.none { it.slot == matchedSlot }) {
                            parsedAssigns.add(SpecialistAssignment(matchedSlot, role, prompt, attachFile))
                        }
                    }
                }
                return ParsedDispatch(false, "", cycleGoal, humanReport, parsedAssigns)
            } catch (_: Exception) {
                // Fallback below
            }
        }

        return ParsedDispatch(
            isCompleted = false,
            finalSummary = "",
            cycleGoal = "Phân tích & nâng cấp vòng $cycle",
            humanReport = "Đội Chuyên gia đang phân tích vòng $cycle để đề xuất bản sửa an toàn.",
            assignments = emptyList()
        )
    }

    private fun extractJsonObject(text: String): String? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1)
        }
        return null
    }
}
