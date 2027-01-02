package com.dnt.aiorchestrator.engine

import com.dnt.aiorchestrator.model.AiSlot
import com.dnt.aiorchestrator.model.CycleStage
import com.dnt.aiorchestrator.model.LoopCycleCard
import com.dnt.aiorchestrator.model.ProjectRecord
import com.dnt.aiorchestrator.model.SpecialistAssignment
import com.dnt.aiorchestrator.model.WorkMode
import com.dnt.aiorchestrator.storage.PrefsManager
import com.dnt.aiorchestrator.storage.ProjectStore
import com.dnt.aiorchestrator.web.AiWebBridge
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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
        fun onCyclesUpdated(cycles: List<LoopCycleCard>)
        fun onRoundCompleted(cycle: Int, maxCycles: Int, humanSummary: String)
        fun onProjectsUpdated()
        fun onCompleted(finalReport: String, totalCycles: Int)
        fun onError(message: String)
    }

    @Volatile
    private var cancelled = false

    private var lastReport: String = ""

    fun getLastReport(): String = lastReport

    fun stop() {
        cancelled = true
        bridge.cancelAllPending()
    }

    suspend fun runHubAndSpokeLoop(
        mode: WorkMode,
        masterGoal: String,
        projectRules: String = ""
    ) {
        cancelled = false
        val managerSlot = prefs.getManagerSlot()
        val coderSlot = prefs.getCoderSlot()
        val specialists = prefs.getSpecialistSlots()
        val maxCycles = prefs.maxCycles

        val projectId = "proj_${System.currentTimeMillis()}"
        val shortTitle = masterGoal.trim().lines().firstOrNull()?.take(52) ?: "Dự án AI"
        val cycles = ArrayList<LoopCycleCard>()
        val roundSummaries = ArrayList<String>()
        val seenGoals = HashSet<String>()
        var consecutiveRepeats = 0
        val report = StringBuilder()

        report.append("# Báo cáo Điều phối Gemini Flow - DNT (v1.0.14)\n\n")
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
                listener.onPhaseChanged(
                    "GIỮ MẠCH DỰ ÁN CŨ",
                    8,
                    "Giữ nguyên link chat cũ trên các AI đang mở (chỉ mở mới ô trống) & hỏi ${coderSlot.shortLabel} tóm tắt..."
                )
                listener.onLog("=== DỰ ÁN CÓ SẴN: GIỮ LINK CHAT CŨ CÁC AI ĐANG MỞ & HỎI ${coderSlot.shortLabel} TÓM TẮT ===")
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
                        bridge.sendPromptWithRetry(coderSlot, buildAutoSummaryPrompt(), prefs.stableSeconds, prefs.maxRetries)
                    }
                    prepJobs.awaitAll()
                    latestCoderData = summaryJob.await()
                }
                if (cancelled) return
                latestCodeFile = bridge.tryCaptureLatestFileFromReply(coderSlot)
                if (latestCodeFile != null) {
                    listener.onLog("Đã tự thu file dự án từ ${coderSlot.shortLabel}: ${latestCodeFile.name}")
                }
                listener.onLog("Đã nhận bản tóm tắt hiện trạng từ ${coderSlot.shortLabel} (${latestCoderData.length} ký tự).")
                report.append("## 0. Hiện trạng dự án đang làm dở (từ ${coderSlot.shortLabel})\n\n")
                report.append(latestCoderData).append("\n\n")
            }

            // ==================== AUTONOMOUS HUB-AND-SPOKE LOOP ====================
            var completedCycles = 0
            var antiRepeatWarning = ""

            for (cycle in 1..maxCycles) {
                if (cancelled) return
                val baseProgress = 12 + (((cycle - 1) * 84) / maxCycles)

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
                    cycleNumber = cycle,
                    goal = "Đang chờ ${managerSlot.shortLabel} đánh giá & phân mảng cho ${specialists.size} Chuyên gia...",
                    specialistRoles = emptyList(),
                    stage = CycleStage.DISPATCHING
                )
                cycles.add(cycleCard)
                listener.onCyclesUpdated(cycles.toList())
                listener.onPhaseChanged(
                    "VÒNG $cycle/$maxCycles: PHÂN VIỆC",
                    baseProgress,
                    "${managerSlot.shortLabel} đang chia việc cho các Chuyên gia..."
                )
                listener.onLog("=== VÒNG $cycle/$maxCycles: ${managerSlot.shortLabel} PHÂN VIỆC ===")

                val dispatchPrompt = buildManagerDispatchPrompt(
                    cycle = cycle,
                    maxCycles = maxCycles,
                    mode = mode,
                    masterGoal = masterGoal,
                    projectRules = projectRules,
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

                val parsedDispatch = parseManagerDispatch(managerDispatchReply, specialists, masterGoal, cycle)
                if (parsedDispatch.isCompleted) {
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
                }

                // Duplicate-cycle guard: stop infinite loops repeating the exact same goal!
                val normGoal = parsedDispatch.cycleGoal.lowercase(Locale.US).replace(Regex("\\s+"), " ").trim()
                if (normGoal.isNotEmpty() && !seenGoals.add(normGoal)) {
                    consecutiveRepeats++
                    listener.onLog("CẢNH BÁO: Phát hiện mục tiêu vòng $cycle trùng vòng trước (lần $consecutiveRepeats)!")
                    if (consecutiveRepeats >= 2) {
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
                    }
                    antiRepeatWarning = "CẢNH BÁO NGHIÊM TRỌNG: Bạn vừa lặp lại đúng mục tiêu cũ '${parsedDispatch.cycleGoal}'! TUYỆT ĐỐI KHÔNG lặp lại bản cũ hay hỏi lại nữa — hãy chuyển sang hạng mục mới kế tiếp, kiểm tra lỗi còn sót hoặc chốt status = \"COMPLETED\" ngay."
                } else {
                    consecutiveRepeats = 0
                    antiRepeatWarning = ""
                }

                // Always engage Specialists when available (no lazy 0-specialist loops!)
                val activeAssignments = if (parsedDispatch.assignments.isNotEmpty()) {
                    parsedDispatch.assignments
                } else {
                    buildFallbackAssignments(specialists, masterGoal, parsedDispatch.cycleGoal, latestCoderData, cycle)
                }

                val fileForSpecialists = latestDiffReport?.diffTextFile ?: latestCodeFile
                val attachedLabel = fileForSpecialists?.name ?: ""
                cycles[cycles.lastIndex] = cycleCard.copy(
                    goal = parsedDispatch.cycleGoal,
                    specialistRoles = activeAssignments.map { "${it.slot.shortLabel}: ${it.domainRole}" },
                    stage = CycleStage.SPECIALISTS_RUNNING,
                    attachedFileName = attachedLabel
                )
                listener.onCyclesUpdated(cycles.toList())

                listener.onPhaseChanged(
                    "VÒNG $cycle: ${activeAssignments.size} CHUYÊN GIA",
                    (baseProgress + 20 / maxCycles).coerceAtMost(95),
                    "Đang chạy song song ${activeAssignments.size} AI Chuyên gia" +
                        if (attachedLabel.isNotEmpty()) " (đính kèm $attachedLabel)..." else "..."
                )
                listener.onLog("--- Chạy SONG SONG ${activeAssignments.size}/${specialists.size} Chuyên gia ---")

                val specialistResults = coroutineScope {
                    activeAssignments.map { assign ->
                        async {
                            val fileToSend = if (assign.attachLatestFile && fileForSpecialists != null && fileForSpecialists.exists()) {
                                fileForSpecialists
                            } else {
                                null
                            }
                            listener.onLog(
                                "  -> Gửi ${assign.slot.shortLabel} [${assign.domainRole}]" +
                                    if (fileToSend != null) " + file ${fileToSend.name}" else ""
                            )
                            val styledPrompt = appendSlotStyleDirective(assign.slot, assign.prompt)
                            val reply = bridge.sendPromptWithRetry(
                                assign.slot,
                                styledPrompt,
                                prefs.stableSeconds,
                                prefs.maxRetries,
                                attachFile = fileToSend
                            )
                            Pair(assign, reply)
                        }
                    }.awaitAll()
                }
                if (cancelled) return

                cycles[cycles.lastIndex] = cycles.last().copy(stage = CycleStage.SYNTHESIZING)
                listener.onCyclesUpdated(cycles.toList())
                listener.onPhaseChanged(
                    "VÒNG $cycle: TỔNG HỢP",
                    (baseProgress + 45 / maxCycles).coerceAtMost(96),
                    "${managerSlot.shortLabel} đang tổng hợp ${specialistResults.size} báo cáo -> giao ${coderSlot.shortLabel}..."
                )
                listener.onLog("--- ${managerSlot.shortLabel} tổng hợp ${specialistResults.size} báo cáo -> giao ${coderSlot.shortLabel} ---")

                val synthesisPrompt = buildManagerSynthesisPrompt(
                    cycle = cycle,
                    cycleGoal = parsedDispatch.cycleGoal,
                    specialistResults = specialistResults
                )
                val rawCoderInstruction = bridge.sendPromptWithRetry(
                    managerSlot,
                    synthesisPrompt,
                    prefs.stableSeconds,
                    prefs.maxRetries
                )
                if (cancelled) return
                val rulesBlock = if (projectRules.isNotBlank()) "[LUẬT THÉP CỦA DỰ ÁN — TUYỆT ĐỐI TUÂN THỦ]\n${projectRules.trim()}\n\n" else ""
                val coderInstruction = appendSlotStyleDirective(coderSlot, rulesBlock + rawCoderInstruction)

                // CODER EXECUTES
                cycles[cycles.lastIndex] = cycles.last().copy(stage = CycleStage.CODING)
                listener.onCyclesUpdated(cycles.toList())
                listener.onPhaseChanged(
                    "VÒNG $cycle: LẬP TRÌNH",
                    (baseProgress + 68 / maxCycles).coerceAtMost(98),
                    "${coderSlot.shortLabel} đang thực thi code & tăng phiên bản vòng $cycle..."
                )
                listener.onLog("--- ${coderSlot.shortLabel} đang viết code vòng $cycle ---")

                latestCoderData = bridge.sendPromptWithRetry(
                    coderSlot,
                    coderInstruction,
                    prefs.stableSeconds,
                    prefs.maxRetries
                )
                if (cancelled) return

                // Auto-download any new file/ZIP produced by Coder & run 0-token local ZIP Diff!
                val newlyCaptured = bridge.tryCaptureLatestFileFromReply(coderSlot)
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
                        latestCoderData = bridge.sendPromptWithRetry(coderSlot, hotfixPrompt, prefs.stableSeconds, prefs.maxRetries)
                        if (cancelled) return
                        val fixedZip = bridge.tryCaptureLatestFileFromReply(coderSlot)
                        if (fixedZip != null && fixedZip != latestCodeFile) {
                            latestDiffReport = ZipDiffAnalyzer.analyze(previousCodeZip, fixedZip, outDir, cycle)
                            latestCodeFile = fixedZip
                            listener.onLog("[SAU VÁ NÓNG] ${latestDiffReport?.humanBadge}")
                        }
                    }
                }

                completedCycles = cycle
                val humanSummary = buildHumanReadableCycleSummary(
                    cycle = cycle,
                    cycleGoal = parsedDispatch.cycleGoal,
                    parsedHumanReport = parsedDispatch.humanReport,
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
                listener.onRoundCompleted(cycle, maxCycles, humanSummary)

                report.append("## Vòng $cycle: ${parsedDispatch.cycleGoal}\n")
                report.append("**Tóm tắt dễ hiểu:** $humanSummary\n\n")
                for ((assign, res) in specialistResults) {
                    report.append("### Phân tích ${assign.slot.shortLabel} (${assign.domainRole})\n").append(res.take(4000)).append("\n\n")
                }
                report.append("### Lệnh tổng hợp giao ${coderSlot.shortLabel}\n").append(coderInstruction.take(4000)).append("\n\n")
                report.append("### Kết quả ${coderSlot.shortLabel}\n").append(latestCoderData.take(6000)).append("\n\n")

                saveProjectProgress(
                    projectId, shortTitle, masterGoal, mode,
                    completedCycles, "Xong vòng $cycle/$maxCycles",
                    humanSummary.take(400),
                    roundSummaries,
                    projectRules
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
        } catch (e: Exception) {
            if (!cancelled) {
                val msg = e.message ?: "Lỗi không xác định trong quá trình điều phối."
                listener.onLog("LỖI: $msg")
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
        projectRules: String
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
                projectRules = projectRules.trim()
            )
        )
        listener.onProjectsUpdated()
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

    private fun buildAutoSummaryPrompt(): String {
        return """
Hãy tóm tắt ngắn gọn, rõ ràng hiện trạng DỰ ÁN ĐANG LÀM DỞ trong cuộc trò chuyện này bằng tiếng Việt dễ hiểu:
1. Phiên bản hiện tại mới nhất là bản nào?
2. Những tính năng/màn hình nào đã hoàn thiện ổn định (KHÔNG ĐƯỢC làm hỏng)?
3. Những lỗi hoặc việc nào còn dang dở cần làm tiếp?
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

        if (projectRules.isNotBlank()) {
            sb.append("### LUẬT THÉP CỦA DỰ ÁN (TUYỆT ĐỐI KHÔNG VI PHẠM)\n")
            sb.append(projectRules.trim()).append("\n\n")
        }
        if (antiRepeatWarning.isNotBlank()) {
            sb.append("⚠️ ").append(antiRepeatWarning).append("\n\n")
        }

        sb.append("### QUY TẮC BẮT BUỘC\n")
        sb.append("1. KHÔNG BAO GIỜ chỉ hỏi lại người dùng hay lặp lại mục tiêu/phiên bản của vòng trước. Mỗi vòng mới PHẢI tăng phiên bản (+1) hoặc chốt status = \"COMPLETED\" nếu đã đủ tốt.\n")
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

    private fun buildManagerSynthesisPrompt(
        cycle: Int,
        cycleGoal: String,
        specialistResults: List<Pair<SpecialistAssignment, String>>
    ): String {
        val sb = StringBuilder()
        sb.append("Dưới đây là kết quả phân tích Vòng $cycle ($cycleGoal) từ ${specialistResults.size} AI Chuyên gia:\n\n")
        for ((assign, reply) in specialistResults) {
            sb.append("### Báo cáo của ${assign.slot.shortLabel} (${assign.domainRole})\n")
            sb.append(reply.take(5000)).append("\n\n")
        }
        sb.append("### NHIỆM VỤ CỦA BẠN (TỔNG HỢP -> GIAO CODE)\n")
        sb.append("Tổng hợp thành **MỘT LỆNH THỰC THI DUY NHẤT** gửi thẳng cho Tài khoản Lập trình:\n")
        sb.append("- Bắt buộc thực thi code ngay, TĂNG PHIÊN BẢN mới lên +1, tuyệt đối KHÔNG chỉ hỏi lại hay lặp lại phiên bản cũ.\n")
        sb.append("- Giữ nguyên mọi tính năng cũ đang chạy tốt, chỉ sửa đúng điểm cần nâng cấp.\n")
        sb.append("- Cuối câu trả lời của Coder, yêu cầu Coder tóm tắt 3 dòng bằng tiếng Việt bình dân: (1) Đã sửa gì, (2) Kiểm tra an toàn có hỏng tính năng cũ không, (3) Phiên bản mới là bao nhiêu.")
        return sb.toString()
    }

    private fun buildFallbackAssignments(
        specialists: List<AiSlot>,
        masterGoal: String,
        cycleGoal: String,
        latestCoderData: String,
        cycle: Int
    ): List<SpecialistAssignment> {
        val defaultRoles = listOf(
            "Kiến trúc & Logic nghiệp vụ",
            "Giao diện UI/UX & Trải nghiệm 1 tay",
            "Kiểm thử lỗi biên & Kiểm tra không hỏng tính năng cũ"
        )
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
        if (parsedHumanReport.isNotBlank()) {
            sb.append(parsedHumanReport.trim())
        } else {
            sb.append("Mục tiêu: ").append(cycleGoal)
        }
        if (diffBadge.isNotBlank()) {
            sb.append("\n• ").append(diffBadge)
        }
        sb.append("\n• Đã huy động: ").append(specialistsUsed.joinToString(", "))
        if (fileName.isNotBlank()) {
            sb.append(" | File: ").append(fileName)
        }
        val firstMeaningful = coderReply.lines()
            .map { it.trim() }
            .firstOrNull { it.length > 25 && !it.startsWith("```") && !it.startsWith("{") && !it.endsWith("}") }
        if (!firstMeaningful.isNullOrBlank()) {
            sb.append("\n• Kết quả Coder: ").append(firstMeaningful.take(180))
        }
        return sb.toString()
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
