package com.dnt.aiorchestrator.engine

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Hybrid JSON-File Handoff Packer (0-token local serializer):
 * 1. Specialists -> Manager: packs all Specialist reports into `specialists_vong_X.json`
 *    so Manager receives full structured reports without bloating or truncating rich-textarea.
 * 2. Manager -> Coder: keeps short instructions (<2,500 chars) as fast inline Markdown,
 *    and auto-packs long instructions (>=2,500 chars) into `coder_task_vong_X.json`.
 */
object HandoffJsonPacker {

    const val CODER_JSON_THRESHOLD_CHARS = 10000

    fun packSpecialistsReport(
        outDir: File,
        cycle: Int,
        maxCycles: Int,
        cycleGoal: String,
        acceptanceCriteria: String,
        architectureBlueprint: String,
        projectFileTree: String,
        specialistResults: List<Pair<String, Pair<String, String>>>
    ): File {
        if (!outDir.exists()) outDir.mkdirs()
        val root = JSONObject()
        root.put("cycle", cycle)
        root.put("max_cycles", maxCycles)
        root.put("goal", cycleGoal)
        if (acceptanceCriteria.isNotBlank()) {
            root.put("acceptance_criteria", acceptanceCriteria)
        }
        if (architectureBlueprint.isNotBlank()) {
            root.put("architecture_blueprint", architectureBlueprint.take(1200))
        }
        if (projectFileTree.isNotBlank()) {
            root.put("project_file_tree", projectFileTree.take(1600))
        }
        val arr = JSONArray()
        for ((slotLabel, roleAndText) in specialistResults) {
            val item = JSONObject()
            item.put("slot", slotLabel)
            item.put("role", roleAndText.first)
            item.put("report", roleAndText.second.take(4500))
            arr.put(item)
        }
        root.put("specialist_reports", arr)

        val outFile = File(outDir, "specialists_vong_${cycle}.json")
        outFile.writeText(root.toString(2), StandardCharsets.UTF_8)
        return outFile
    }

    fun packCoderTaskIfLong(
        outDir: File,
        cycle: Int,
        maxCycles: Int,
        phaseLabel: String,
        cycleGoal: String,
        fullInstruction: String,
        thresholdChars: Int = CODER_JSON_THRESHOLD_CHARS
    ): File? {
        if (fullInstruction.length < thresholdChars) return null
        if (!outDir.exists()) outDir.mkdirs()
        val root = JSONObject()
        root.put("cycle", cycle)
        root.put("max_cycles", maxCycles)
        root.put("phase", phaseLabel)
        root.put("goal", cycleGoal)
        root.put("instruction", fullInstruction)

        val outFile = File(outDir, "coder_task_vong_${cycle}.json")
        outFile.writeText(root.toString(2), StandardCharsets.UTF_8)
        return outFile
    }
}
