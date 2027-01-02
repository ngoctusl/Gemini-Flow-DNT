package com.dnt.aiorchestrator

import com.dnt.aiorchestrator.engine.ZipDiffAnalyzer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipDiffAnalyzerTest {

    private fun createZip(file: File, entries: Map<String, String>) {
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
        }
    }

    @Test
    fun analyze_baselineZip_detectsCleanSyntaxAndBuildsTree() {
        val tempDir = Files.createTempDirectory("dnt_zip_base").toFile()
        try {
            val zipV1 = File(tempDir, "app_v1.zip")
            createZip(
                zipV1,
                mapOf(
                    "src/Main.kt" to "package demo\nfun main() { println(\"ok\") }\n",
                    "src/config.json" to "{\"version\": 1}"
                )
            )
            val report = ZipDiffAnalyzer.analyze(null, zipV1, tempDir, 1)
            assertTrue(report.humanBadge.contains("Bản gốc vòng 1"))
            assertTrue(report.syntaxErrors.isEmpty())
            assertFalse(report.hasTruncationRisk)
            assertTrue(report.fileTreeSummary.contains("Main.kt"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun analyze_diffZip_detectsDeletedFileTruncationAndBrokenBraces() {
        val tempDir = Files.createTempDirectory("dnt_zip_diff").toFile()
        try {
            val longFileV1 = (1..60).joinToString("\n") { "val line$it = $it" }
            val zipV1 = File(tempDir, "app_v1.zip")
            createZip(
                zipV1,
                mapOf(
                    "src/Core.kt" to "package demo\n$longFileV1\n",
                    "src/KeepMe.kt" to "package demo\nfun keep() {}\n"
                )
            )

            val zipV2 = File(tempDir, "app_v2.zip")
            createZip(
                zipV2,
                mapOf(
                    "src/Core.kt" to "package demo\nfun broken() {\n  if (true) {\n    val x = 1\n"
                )
            )

            val report = ZipDiffAnalyzer.analyze(zipV1, zipV2, tempDir, 2)
            assertTrue(report.hasTruncationRisk)
            assertTrue(report.warnings.any { it.contains("KeepMe.kt") })
            assertTrue(report.warnings.any { it.contains("Core.kt") })
            assertTrue(report.syntaxErrors.isNotEmpty())
            assertNotNull(report.diffTextFile)
            assertTrue(report.diffTextFile!!.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
