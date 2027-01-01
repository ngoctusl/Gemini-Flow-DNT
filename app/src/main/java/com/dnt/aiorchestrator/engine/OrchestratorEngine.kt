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
        masterGoal: String
    ) {
        cancelled = false
        val managerSlot = prefs.getManagerSlot()
        val coderSlot = prefs.getCoderSlot()
        val specialists = prefs.getSpecialistSlots()
        val maxCycles = prefs.maxCycles

        val projectId = "proj_${System.currentTimeMillis()}"
        val shortTitle = masterGoal.trim().lines().firstOrNull()?.take(52) ?: "Dự án AI"
        val cycles = ArrayList<LoopCycleCard>()
        val report = StringBuilder()

        report.append("# Báo cáo Điều phối Gemini Flow - DNT (v1.0.10)\n\n")
        report.append("- **Chế độ:** ").append(if (mode == WorkMode.NEW_PROJECT) "Dự án MỚI" else "Dự án CÓ SẴN").append("\n")
        report.append("- **TK Tổng hợp (Manager):** ").append(managerSlot.shortLabel).append("\n")
        report.append("- **TK Chuyên Lập trình (Coder):** ").append(coderSlot.shortLabel).append("\n")
        report.append("- **Đội Chuyên gia sẵn có (${specialists.size} con):** ").append(specialists.joinToString(", ") { it.shortLabel }).append("\n")
        report.append("- **Yêu cầu tổng:** ").append(masterGoal.trim()).append("\n\n")

        saveProjectProgress(projectId, shortTitle, masterGoal, mode, 0, "Đang khởi tạo...", "")

        try {
            var latestCoderData = ""

            // ==================== STEP 0: PREPARE SESSIONS ====================
            if (mode == WorkMode.NEW_PROJECT) {
                listener.onPhaseChanged(
                    "MỞ CHAT MỚI",
                    5,
                    "Đang tự mở New Chat & áp chế độ mặc định trên cả ${prefs.activeSlotCount} tài khoản..."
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
                    "TÓM TẮT DỰ ÁN CŨ",
                    8,
                    "Giữ nguyên đoạn chat ${coderSlot.shortLabel} (TK Code), tự hỏi tóm tắt & mở New Chat cho các TK còn lại..."
                )
                listener.onLog("=== DỰ ÁN CÓ SẴN: HỎI ${coderSlot.shortLabel} TÓM TẮT & MỞ NEW CHAT CÁC TK KHÁC ===")
                coroutineScope {
                    val otherSlots = prefs.getActiveSlots().filter { it != coderSlot }
                    val resetJobs = otherSlots.map { slot ->
                        val cfg = prefs.getSlotConfig(slot)
                        async { bridge.openFreshNewChat(slot, cfg.url, cfg.geminiModel, cfg.webMode) }
                    }
                    val summaryJob = async {
                        val coderCfg = prefs.getSlotConfig(coderSlot)
                        bridge.applyPreferredModelAndMode(coderSlot, coderCfg.geminiModel, coderCfg.webMode)
                        bridge.sendPromptWithRetry(coderSlot, buildAutoSummaryPrompt(), prefs.stableSeconds, prefs.maxRetries)
                    }
                    resetJobs.awaitAll()
                    latestCoderData = summaryJob.await()
                }
                if (cancelled) return
                listener.onLog("Đã nhận bản tóm tắt dự án từ ${coderSlot.shortLabel} (${latestCoderData.length} ký tự).")
                report.append("## 0. Hiện trạng dự án đang làm dở (từ ${coderSlot.shortLabel})\n\n")
                report.append(latestCoderData).append("\n\n")
            }

            // ==================== AUTONOMOUS HUB-AND-SPOKE LOOP ====================
            var completedCycles = 0

            for (cycle in 1..maxCycles) {
                if (cancelled) return
                val baseProgress = 12 + (((cycle - 1) * 84) / maxCycles)

                val cycleCard = LoopCycleCard(
                    cycleNumber = cycle,
                    goal = "Đang chờ ${managerSlot.shortLabel} đánh giá & chọn số lượng AI cần gọi...",
                    specialistRoles = emptyList(),
                    stage = CycleStage.DISPATCHING
                )
                cycles.add(cycleCard)
                listener.onCyclesUpdated(cycles.toList())
                listener.onPhaseChanged(
                    "VÒNG $cycle: ĐÁNH GIÁ",
                    baseProgress,
                    "${managerSlot.shortLabel} đang tự quyết định cần gọi mấy con Chuyên gia..."
                )
                listener.onLog("=== VÒNG $cycle/$maxCycles: ${managerSlot.shortLabel} ĐÁNH GIÁ & CHỌN AI ===")

                val dispatchPrompt = buildManagerDispatchPrompt(
                    cycle = cycle,
                    maxCycles = maxCycles,
                    mode = mode,
                    masterGoal = masterGoal,
                    specialists = specialists,
                    latestCoderData = latestCoderData
                )
                val managerDispatchReply = bridge.sendPromptWithRetry(managerSlot, dispatchPrompt, prefs.stableSeconds, prefs.maxRetries)
                if (cancelled) return

                val parsedDispatch = parseManagerDispatch(managerDispatchReply, specialists, masterGoal, cycle)
                if (parsedDispatch.isCompleted) {
                    cycles[cycles.lastIndex] = cycleCard.copy(
                        goal = "Đã hoàn tất 100% yêu cầu!",
                        stage = CycleStage.COMPLETED
                    )
                    listener.onCyclesUpdated(cycles.toList())
                    listener.onLog("${managerSlot.shortLabel} xác nhận ĐÃ HOÀN TẤT TOÀN BỘ YÊU CẦU ở vòng $cycle!")
                    report.append("## Tổng kết hoàn tất (từ ${managerSlot.shortLabel})\n\n")
                    report.append(parsedDispatch.finalSummary.ifBlank { managerDispatchReply }).append("\n")
                    saveProjectProgress(
                        projectId, shortTitle, masterGoal, mode,
                        completedCycles, "HOÀN TẤT",
                        parsedDispatch.finalSummary.ifBlank { managerDispatchReply }.take(400)
                    )
                    break
                }

                val coderInstruction: String
                val specialistResults: List<Pair<SpecialistAssignment, String>>

                if (parsedDispatch.assignments.isEmpty() && parsedDispatch.directCoderPrompt.isNotBlank()) {
                    // Smart fast-path: Manager decided no specialist is needed for a tiny fix!
                    specialistResults = emptyList()
                    coderInstruction = appendSlotStyleDirective(coderSlot, parsedDispatch.directCoderPrompt)
                    cycles[cycles.lastIndex] = cycleCard.copy(
                        goal = parsedDispatch.cycleGoal,
                        specialistRoles = listOf("Chạy nhanh: Giao thẳng ${coderSlot.shortLabel} (0 chuyên gia)"),
                        stage = CycleStage.CODING
                    )
                    listener.onCyclesUpdated(cycles.toList())
                    listener.onLog("--- Vòng $cycle là việc gọn -> ${managerSlot.shortLabel} giao thẳng ${coderSlot.shortLabel} để tiết kiệm lượt ---")
                } else {
                    cycles[cycles.lastIndex] = cycleCard.copy(
                        goal = parsedDispatch.cycleGoal,
                        specialistRoles = parsedDispatch.assignments.map { "${it.slot.shortLabel}: ${it.domainRole}" },
                        stage = CycleStage.SPECIALISTS_RUNNING
                    )
                    listener.onCyclesUpdated(cycles.toList())

                    listener.onPhaseChanged(
                        "VÒNG $cycle: ${parsedDispatch.assignments.size}/${specialists.size} AI",
                        (baseProgress + 20 / maxCycles).coerceAtMost(95),
                        "${managerSlot.shortLabel} chọn gọi ${parsedDispatch.assignments.size}/${specialists.size} Chuyên gia chạy song song..."
                    )
                    listener.onLog("--- Chạy SONG SONG ${parsedDispatch.assignments.size}/${specialists.size} Chuyên gia ---")

                    specialistResults = coroutineScope {
                        parsedDispatch.assignments.map { assign ->
                            async {
                                listener.onLog("  -> Gửi ${assign.slot.shortLabel} [${assign.domainRole}]")
                                val styledPrompt = appendSlotStyleDirective(assign.slot, assign.prompt)
                                val fileToAttach = if (assign.attachLatestFile) bridge.getLatestCapturedFile() else null
                                val reply = bridge.sendPromptWithRetry(
                                    assign.slot,
                                    styledPrompt,
                                    prefs.stableSeconds,
                                    prefs.maxRetries,
                                    attachFile = fileToAttach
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
                        "${managerSlot.shortLabel} đang tổng hợp kết quả thành lệnh giao cho ${coderSlot.shortLabel}..."
                    )
                    listener.onLog("--- ${managerSlot.shortLabel} tổng hợp kết quả -> giao ${coderSlot.shortLabel} ---")

                    val synthesisPrompt = buildManagerSynthesisPrompt(
                        cycle = cycle,
                        cycleGoal = parsedDispatch.cycleGoal,
                        specialistResults = specialistResults
                    )
                    val rawCoderInstruction = bridge.sendPromptWithRetry(managerSlot, synthesisPrompt, prefs.stableSeconds, prefs.maxRetries)
                    if (cancelled) return
                    coderInstruction = appendSlotStyleDirective(coderSlot, rawCoderInstruction)
                }

                // CODER EXECUTES
                cycles[cycles.lastIndex] = cycles.last().copy(stage = CycleStage.CODING)
                listener.onCyclesUpdated(cycles.toList())
                listener.onPhaseChanged(
                    "VÒNG $cycle: LẬP TRÌNH",
                    (baseProgress + 68 / maxCycles).coerceAtMost(98),
                    "${coderSlot.shortLabel} (Chuyên Code) đang thực thi vòng $cycle..."
                )
                listener.onLog("--- ${coderSlot.shortLabel} đang viết code / xử lý vòng $cycle ---")

                latestCoderData = bridge.sendPromptWithRetry(coderSlot, coderInstruction, prefs.stableSeconds, prefs.maxRetries)
                if (cancelled) return

                completedCycles = cycle
                cycles[cycles.lastIndex] = cycles.last().copy(stage = CycleStage.COMPLETED)
                listener.onCyclesUpdated(cycles.toList())

                report.append("## Vòng $cycle: ${parsedDispatch.cycleGoal}\n\n")
                for ((assign, res) in specialistResults) {
                    report.append("### Phân tích ${assign.slot.shortLabel} (${assign.domainRole})\n").append(res.take(4000)).append("\n\n")
                }
                report.append("### Lệnh tổng hợp giao ${coderSlot.shortLabel}\n").append(coderInstruction.take(4000)).append("\n\n")
                report.append("### Kết quả ${coderSlot.shortLabel}\n").append(latestCoderData.take(6000)).append("\n\n")

                saveProjectProgress(
                    projectId, shortTitle, masterGoal, mode,
                    completedCycles, "Xong vòng $cycle/$maxCycles",
                    latestCoderData.take(400)
                )
            }

            lastReport = report.toString()
            listener.onPhaseChanged(
                "HOÀN TẤT",
                100,
                "Quy trình Đa-AI đã hoàn tất sau $completedCycles vòng lặp tự động!"
            )
            listener.onCompleted(lastReport, completedCycles)
        } catch (e: Exception) {
            if (!cancelled) {
                saveProjectProgress(projectId, shortTitle, masterGoal, mode, cycles.size, "Lỗi/Tạm dừng", e.message ?: "")
                listener.onError("Lỗi điều phối: ${e.message ?: "Không xác định"}")
            }
        }
    }

    private fun appendSlotStyleDirective(slot: AiSlot, basePrompt: String): String {
        val cfg = prefs.getSlotConfig(slot)
        val sb = StringBuilder(basePrompt.trim())
        sb.append("\n\n[Cấu hình phong cách mặc định cho ${slot.shortLabel}]: ").append(cfg.workStyle.directiveVi)
        if (cfg.customNote.isNotBlank()) {
            sb.append(" Ghi chú riêng: ").append(cfg.customNote)
        }
        return sb.toString()
    }

    private fun saveProjectProgress(
        id: String,
        title: String,
        masterGoal: String,
        mode: WorkMode,
        cyclesDone: Int,
        status: String,
        summary: String
    ) {
        val now = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date())
        projectStore.upsert(
            ProjectRecord(
                id = id,
                title = title,
                masterGoal = masterGoal,
                modeName = if (mode == WorkMode.NEW_PROJECT) "Dự án mới" else "Dự án có sẵn",
                updatedAt = now,
                cyclesCompleted = cyclesDone,
                status = status,
                latestSummary = summary
            )
        )
        listener.onProjectsUpdated()
    }

    private data class ParsedDispatch(
        val isCompleted: Boolean,
        val finalSummary: String,
        val cycleGoal: String,
        val directCoderPrompt: String,
        val assignments: List<SpecialistAssignment>
    )

    private fun buildAutoSummaryPrompt(): String {
        return """
            Hãy tóm tắt ngắn gọn, chính xác hiện trạng dự án phần mềm đang làm dở trong cuộc trò chuyện này để tôi chuyển cho Tài khoản Tổng hợp điều phối tiếp:
            1. Tên dự án, nền tảng, ngôn ngữ & phiên bản hiện tại.
            2. Kiến trúc chính, danh sách file/module quan trọng và luồng dữ liệu.
            3. Các tính năng đã hoàn thành và đang chạy ổn.
            4. Các lỗi/tồn đọng hoặc ràng buộc bắt buộc phải giữ nguyên.
            Chỉ tóm tắt súc tích dạng gạch đầu dòng, chưa viết code mới ở bước này.
        """.trimIndent()
    }

    private fun buildManagerDispatchPrompt(
        cycle: Int,
        maxCycles: Int,
        mode: WorkMode,
        masterGoal: String,
        specialists: List<AiSlot>,
        latestCoderData: String
    ): String {
        val rosterDesc = specialists.joinToString("\n") { s ->
            val cfg = prefs.getSlotConfig(s)
            val extra = if (cfg.customNote.isNotBlank()) " | Ghi chú: ${cfg.customNote}" else ""
            "- ${s.shortLabel}: ${cfg.workStyle.labelVi}$extra"
        }
        val sb = StringBuilder()

        if (cycle == 1) {
            val mgrCfg = prefs.getSlotConfig(prefs.getManagerSlot())
            sb.append("Bạn là TÀI KHOẢN TỔNG HỢP & ĐIỀU PHỐI (Tech Lead / PM) của đội Đa-AI.\n")
            sb.append("Phong cách điều phối của bạn: ").append(mgrCfg.workStyle.directiveVi).append("\n")
            if (mgrCfg.customNote.isNotBlank()) {
                sb.append("Ghi chú riêng cho bạn: ").append(mgrCfg.customNote).append("\n")
            }
            sb.append("\nĐội của bạn hiện có:\n")
            sb.append("- 1 Tài khoản chuyên Lập trình (${prefs.getCoderSlot().shortLabel}).\n")
            sb.append("- ${specialists.size} Tài khoản Chuyên gia sẵn sàng phân tích:\n$rosterDesc\n\n")
            sb.append("QUY TẮC THÔNG MINH: Bạn TỰ QUYẾT ĐỊNH cần gọi BAO NHIÊU con Chuyên gia (1 đến ${specialists.size} con, hoặc 0 con nếu chỉ cần sửa 1 lỗi rất nhỏ bằng direct_coder_prompt) tùy độ khó vòng hiện tại để vừa tối ưu chất lượng vừa tiết kiệm lượt!\n\n")
            sb.append("### Yêu cầu tổng của người dùng (${if (mode == WorkMode.NEW_PROJECT) "Dự án MỚI" else "Dự án CÓ SẴN"})\n")
            sb.append(masterGoal.trim()).append("\n\n")
            if (latestCoderData.isNotBlank()) {
                sb.append("### Hiện trạng dự án hiện có (do TK Lập trình tóm tắt)\n")
                sb.append(latestCoderData.take(6000)).append("\n\n")
            }
        } else {
            sb.append("=== BÁO CÁO KẾT QUẢ TỪ TÀI KHOẢN LẬP TRÌNH SAU VÒNG ${cycle - 1} ===\n")
            sb.append(latestCoderData.take(9000)).append("\n\n")
            sb.append("Đội Chuyên gia hiện có:\n$rosterDesc\n\n")
            sb.append("Hãy tự đánh giá kết quả trên:\n")
            sb.append("- Nếu toàn bộ yêu cầu đã hoàn tất trọn vẹn, đã qua kiểm tra UI/UX & lỗi biên ổn thỏa: trả về status = \"COMPLETED\".\n")
            sb.append("- Nếu cần làm tiếp hoặc soi lỗi vòng $cycle/$maxCycles: trả về status = \"CONTINUE\" và CHỦ ĐỘNG CHỌN đúng số lượng Chuyên gia cần thiết (1..${specialists.size} con, hoặc assignments rỗng + direct_coder_prompt nếu chỉ cần sửa nhanh 1 chỗ).\n\n")
        }

        val latestFile = bridge.getLatestCapturedFile()
        if (latestFile != null) {
            sb.append("### File mới nhất vừa thu được từ hệ thống: ").append(latestFile.name).append("\n")
            sb.append("Nếu con Chuyên gia nào cần nhận file này để kiểm tra/phân tích, hãy thêm \"attach_latest_file\": true vào mục của con đó.\n\n")
        }
        sb.append("### ĐỊNH DẠNG JSON BẮT BUỘC\n")
        sb.append("Trả về DUY NHẤT một khối ```json đúng mẫu:\n")
        sb.append("```json\n")
        sb.append("{\n")
        sb.append("  \"status\": \"CONTINUE\",\n")
        sb.append("  \"cycle_goal\": \"Mục tiêu ngắn gọn của vòng $cycle\",\n")
        sb.append("  \"final_summary\": \"Chỉ điền khi status là COMPLETED\",\n")
        sb.append("  \"direct_coder_prompt\": \"Chỉ điền khi assignments rỗng (việc quá nhỏ không cần gọi chuyên gia)\",\n")
        sb.append("  \"assignments\": [\n")
        sb.append("    {\"slot\": \"${specialists.first().shortLabel}\", \"role\": \"Mảng chuyên môn cụ thể\", \"attach_latest_file\": false, \"prompt\": \"Yêu cầu chi tiết gửi riêng cho con này\"}\n")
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
        sb.append("Dưới đây là kết quả phân tích Vòng $cycle ($cycleGoal) từ ${specialistResults.size} AI Chuyên gia bạn vừa gọi:\n\n")
        for ((assign, reply) in specialistResults) {
            sb.append("### Báo cáo của ${assign.slot.shortLabel} (${assign.domainRole})\n")
            sb.append(reply.take(5500)).append("\n\n")
        }
        sb.append("### NHIỆM VỤ CỦA BẠN (TÀI KHOẢN TỔNG HỢP)\n")
        sb.append("Hãy tổng hợp toàn bộ ý hay, giao diện UI/UX, kiến trúc và các lỗi biên cần phòng ngừa thành **MỘT LỆNH GIAO VIỆC DUY NHẤT, RÕ RÀNG, CHI TIẾT NHẤT** để chuyển thẳng cho Tài khoản chuyên Lập trình.\n")
        sb.append("- Loại bỏ phần trùng lặp/mâu thuẫn giữa các chuyên gia.\n")
        sb.append("- Viết trực tiếp nội dung lệnh giao việc (bỏ lời mở đầu dài dòng).")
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
                if (status == "COMPLETED" || status == "DONE") {
                    return ParsedDispatch(true, finalSummary, "Hoàn tất", "", emptyList())
                }
                val cycleGoal = obj.optString("cycle_goal", "Phân tích & triển khai vòng $cycle").trim()
                val directCoder = obj.optString("direct_coder_prompt", "").trim()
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
                        val attachFile = item.optBoolean("attach_latest_file", false)
                        if (prompt.isNotEmpty() && parsedAssigns.none { it.slot == matchedSlot }) {
                            parsedAssigns.add(SpecialistAssignment(matchedSlot, role, prompt, attachFile))
                        }
                    }
                }
                if (parsedAssigns.isNotEmpty() || directCoder.isNotBlank()) {
                    return ParsedDispatch(false, "", cycleGoal, directCoder, parsedAssigns)
                }
            } catch (_: Exception) {
                // Fallback below
            }
        }

        val firstSlot = specialists.first()
        val fallbackAssign = SpecialistAssignment(
            slot = firstSlot,
            domainRole = prefs.getSlotConfig(firstSlot).workStyle.labelVi,
            prompt = "Phân tích kỹ thuật, UI/UX và lỗi biên cho vòng $cycle.\nYêu cầu dự án: $masterGoal\nGhi chú Quản lý:\n${reply.take(3000)}"
        )
        return ParsedDispatch(false, "", "Phân tích & triển khai vòng $cycle", "", listOf(fallbackAssign))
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
