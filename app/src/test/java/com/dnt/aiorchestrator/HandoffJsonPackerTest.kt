package com.dnt.aiorchestrator

import com.dnt.aiorchestrator.engine.HandoffJsonPacker
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class HandoffJsonPackerTest {

    @Test
    fun packSpecialistsReport_writesValidStructuredJson() {
        val tempDir = Files.createTempDirectory("dnt_handoff_test").toFile()
        try {
            val hugeReport = "A".repeat(6000)
            val outFile = HandoffJsonPacker.packSpecialistsReport(
                outDir = tempDir,
                cycle = 3,
                maxCycles = 15,
                cycleGoal = "Tối ưu WebView nền",
                acceptanceCriteria = "Không treo tab nền",
                architectureBlueprint = "MVVM + WebView Multi-Profile",
                projectFileTree = "MainActivity.kt\nAiWebBridge.kt",
                specialistResults = listOf(
                    "TK 3" to ("Kiến trúc sư" to "Báo cáo ngắn gọn"),
                    "TK 4" to ("Hiệu năng" to hugeReport)
                )
            )
            assertTrue(outFile.exists())
            assertEquals("specialists_vong_3.json", outFile.name)

            val json = JSONObject(outFile.readText(StandardCharsets.UTF_8))
            assertEquals(3, json.getInt("cycle"))
            assertEquals(15, json.getInt("max_cycles"))
            assertEquals("Tối ưu WebView nền", json.getString("goal"))
            val arr = json.getJSONArray("specialist_reports")
            assertEquals(2, arr.length())
            assertEquals("TK 3", arr.getJSONObject(0).getString("slot"))
            assertEquals(4500, arr.getJSONObject(1).getString("report").length)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun packCoderTaskIfLong_respectsThreshold() {
        val tempDir = Files.createTempDirectory("dnt_coder_test").toFile()
        try {
            val shortFile = HandoffJsonPacker.packCoderTaskIfLong(
                outDir = tempDir,
                cycle = 1,
                maxCycles = 5,
                phaseLabel = "Dựng khung",
                cycleGoal = "Khởi tạo",
                fullInstruction = "Lệnh ngắn dưới ngưỡng"
            )
            assertNull(shortFile)

            val longText = "X".repeat(HandoffJsonPacker.CODER_JSON_THRESHOLD_CHARS + 50)
            val longFile = HandoffJsonPacker.packCoderTaskIfLong(
                outDir = tempDir,
                cycle = 2,
                maxCycles = 5,
                phaseLabel = "Nâng cấp",
                cycleGoal = "Mở rộng tính năng",
                fullInstruction = longText
            )
            assertNotNull(longFile)
            assertEquals("coder_task_vong_2.json", longFile!!.name)
            val json = JSONObject(longFile.readText(StandardCharsets.UTF_8))
            assertEquals(2, json.getInt("cycle"))
            assertEquals(longText.length, json.getString("instruction").length)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
