package com.dnt.aiorchestrator

import com.dnt.aiorchestrator.model.AiSlot
import com.dnt.aiorchestrator.model.RoadmapStage
import com.dnt.aiorchestrator.storage.LogEntry
import com.dnt.aiorchestrator.storage.LogSeverity
import org.junit.Assert.assertEquals
import org.junit.Test

class OrchestratorModelsTest {

    @Test
    fun aiSlots_have12UniqueProfilesAndSequentialIndices() {
        val slots = AiSlot.entries
        assertEquals(12, slots.size)
        assertEquals(12, slots.map { it.profileName }.toSet().size)
        assertEquals(12, slots.map { it.shortLabel }.toSet().size)
        slots.forEachIndexed { idx, slot ->
            assertEquals(idx, slot.index)
            assertEquals("TK ${idx + 1}", slot.shortLabel)
        }
    }

    @Test
    fun roadmapStage_translatesStandardPhasesToVietnamese() {
        assertEquals("Dựng khung", RoadmapStage(1, "SCAFFOLD", "t", "c").phaseLabelVi())
        assertEquals("Tính năng", RoadmapStage(2, "FEATURE", "t", "c").phaseLabelVi())
        assertEquals("Sửa lỗi", RoadmapStage(3, "TEST_FIX", "t", "c").phaseLabelVi())
        assertEquals("Nâng cấp", RoadmapStage(4, "UPGRADE_POLISH", "t", "c").phaseLabelVi())
        assertEquals("Chốt bản sạch", RoadmapStage(5, "FINAL_QA", "t", "c").phaseLabelVi())
    }

    @Test
    fun logEntry_formatsTimestampAndMessage() {
        val entry = LogEntry("22:15:00.123", LogSeverity.PHASE, "=== VÒNG 1 ===")
        assertEquals("[22:15:00.123] === VÒNG 1 ===", entry.formatted())
    }
}
