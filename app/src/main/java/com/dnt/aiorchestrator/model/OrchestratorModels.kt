package com.dnt.aiorchestrator.model

enum class WorkMode {
    NEW_PROJECT,
    CONTINUE_EXISTING
}

enum class AiSlot(val index: Int, val shortLabel: String, val profileName: String) {
    SLOT_1(0, "TK 1", "ai_profile_slot_0"),
    SLOT_2(1, "TK 2", "ai_profile_slot_1"),
    SLOT_3(2, "TK 3", "ai_profile_slot_2"),
    SLOT_4(3, "TK 4", "ai_profile_slot_3"),
    SLOT_5(4, "TK 5", "ai_profile_slot_4"),
    SLOT_6(5, "TK 6", "ai_profile_slot_5"),
    SLOT_7(6, "TK 7", "ai_profile_slot_6"),
    SLOT_8(7, "TK 8", "ai_profile_slot_7"),
    SLOT_9(8, "TK 9", "ai_profile_slot_8"),
    SLOT_10(9, "TK 10", "ai_profile_slot_9"),
    SLOT_11(10, "TK 11", "ai_profile_slot_10"),
    SLOT_12(11, "TK 12", "ai_profile_slot_11")
}

enum class PreferredGeminiModel(val labelVi: String, val jsKeyword: String) {
    DEFAULT("Mặc định của trang web", ""),
    NEON("Tự chọn Gemini Neon", "Neon"),
    HELIUM("Tự chọn Gemini Helium (Nhanh)", "Helium"),
    ARGON("Tự chọn Gemini Argon (Pro)", "Argon"),
    CARBON("Tự chọn Gemini Carbon (Ultra)", "Carbon")
}

enum class PreferredWebMode(val labelVi: String, val jsKeywords: String) {
    DEFAULT("Mặc định của trang web", ""),
    CHAT("Chế độ Chat (Trò chuyện)", "chat|trò chuyện"),
    TASK("Chế độ Giao nhiệm vụ (Task)", "task|nhiệm vụ|giao nhiệm vụ"),
    CANVAS("Bật Canvas / Code (nếu có)", "canvas")
}

enum class SlotWorkStyle(val labelVi: String, val directiveVi: String) {
    TASK_STRUCTURED(
        "Giao nhiệm vụ (Ngắn gọn, checklist)",
        "Phong cách Giao nhiệm vụ: Trả lời ngắn gọn, súc tích dạng checklist và hành động cụ thể, không lan man."
    ),
    CHAT_DEEP(
        "Chat phân tích sâu (Gợi mở nhiều ý tưởng)",
        "Phong cách Chat phân tích sâu: Thảo luận đa chiều, phản biện kỹ và chủ động đề xuất nhiều phương án hay."
    ),
    CODE_CLEAN(
        "Chuyên Code sạch & Tối ưu",
        "Phong cách Chuyên Code: Tập trung mã nguồn sạch, đủ import, xử lý triệt để trường hợp biên, bỏ lời thừa."
    ),
    UI_NEON(
        "Thiết kế UI phong cách Neon / Dark hiện đại",
        "Phong cách UI Neon / Dark: Ưu tiên giao diện nền tối sang trọng, điểm nhấn phát sáng Neon tinh tế, kính mờ Glassmorphism, tương phản rõ và mượt mắt."
    ),
    UI_MINIMAL(
        "Thiết kế UI Tối giản / Dễ dùng 1 tay",
        "Phong cách UI Tối giản: Bố cục thoáng sạch, chữ rõ, nút to dễ thao tác 1 tay, giảm tối đa số bước bấm cho người dùng."
    )
}

data class SlotProfileConfig(
    val url: String,
    val workStyle: SlotWorkStyle,
    val geminiModel: PreferredGeminiModel = PreferredGeminiModel.NEON,
    val webMode: PreferredWebMode = PreferredWebMode.DEFAULT,
    val customNote: String = ""
)

data class AiProviderPreset(
    val name: String,
    val url: String
)

data class SpecialistAssignment(
    val slot: AiSlot,
    val domainRole: String,
    val prompt: String,
    val attachLatestFile: Boolean = true
)

enum class CycleStage(val labelVi: String) {
    DISPATCHING("TK Tổng hợp đang đánh giá & chia mảng cho Chuyên gia..."),
    SPECIALISTS_RUNNING("Các AI Chuyên gia đang phân tích song song..."),
    SYNTHESIZING("TK Tổng hợp đang gom kết quả & viết lệnh Code..."),
    CODING("TK Lập trình đang viết code & tăng phiên bản..."),
    COMPLETED("Hoàn thành vòng"),
    STOPPED("Đã dừng")
}

data class LoopCycleCard(
    val cycleNumber: Int,
    val goal: String,
    val specialistRoles: List<String>,
    var stage: CycleStage,
    val humanReport: String = "",
    val attachedFileName: String = ""
)

data class RoadmapStage(
    val stageNumber: Int,
    val phase: String,
    val title: String,
    val acceptanceCriteria: String,
    val completed: Boolean = false
) {
    fun phaseLabelVi(): String = when (phase) {
        "SCAFFOLD" -> "Dựng khung"
        "FEATURE" -> "Tính năng"
        "TEST_FIX" -> "Sửa lỗi"
        "UPGRADE_POLISH" -> "Nâng cấp"
        "FINAL_QA" -> "Chốt bản sạch"
        else -> phase
    }
}

data class ProjectRecord(
    val id: String,
    val title: String,
    val masterGoal: String,
    val modeName: String,
    val updatedAt: String,
    val cyclesCompleted: Int,
    val status: String,
    val latestSummary: String,
    val slotChatUrls: Map<String, String> = emptyMap(),
    val roundSummaries: List<String> = emptyList(),
    val projectRules: String = "",
    val architectureBlueprint: String = "",
    val roadmapLines: List<String> = emptyList()
)

enum class SlotRuntimeState {
    IDLE,
    RUNNING,
    DONE,
    ERROR,
    QUARANTINED
}
