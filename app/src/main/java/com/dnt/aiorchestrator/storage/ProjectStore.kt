package com.dnt.aiorchestrator.storage

import android.content.Context
import android.content.SharedPreferences
import com.dnt.aiorchestrator.model.ProjectRecord
import org.json.JSONArray
import org.json.JSONObject

class ProjectStore(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("ai_orchestrator_projects", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_PROJECTS = "saved_projects_json"
    }

    fun getAll(): List<ProjectRecord> {
        val raw = prefs.getString(KEY_PROJECTS, "[]") ?: "[]"
        val out = ArrayList<ProjectRecord>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val urlMap = LinkedHashMap<String, String>()
                val urlsObj = o.optJSONObject("slotChatUrls")
                if (urlsObj != null) {
                    val keys = urlsObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = urlsObj.optString(k, "").trim()
                        if (v.isNotEmpty()) urlMap[k] = v
                    }
                }
                val summaries = ArrayList<String>()
                val sumArr = o.optJSONArray("roundSummaries")
                if (sumArr != null) {
                    for (j in 0 until sumArr.length()) {
                        val s = sumArr.optString(j, "").trim()
                        if (s.isNotEmpty()) summaries.add(s)
                    }
                }
                val roadmap = ArrayList<String>()
                val rmArr = o.optJSONArray("roadmapLines")
                if (rmArr != null) {
                    for (j in 0 until rmArr.length()) {
                        val r = rmArr.optString(j, "").trim()
                        if (r.isNotEmpty()) roadmap.add(r)
                    }
                }
                out.add(
                    ProjectRecord(
                        id = o.optString("id", ""),
                        title = o.optString("title", "Dự án"),
                        masterGoal = o.optString("masterGoal", ""),
                        modeName = o.optString("modeName", ""),
                        updatedAt = o.optString("updatedAt", ""),
                        cyclesCompleted = o.optInt("cyclesCompleted", 0),
                        status = o.optString("status", ""),
                        latestSummary = o.optString("latestSummary", ""),
                        slotChatUrls = urlMap,
                        roundSummaries = summaries,
                        projectRules = o.optString("projectRules", ""),
                        architectureBlueprint = o.optString("architectureBlueprint", ""),
                        roadmapLines = roadmap
                    )
                )
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return out
    }

    fun upsert(record: ProjectRecord) {
        val list = getAll().filter { it.id != record.id }.toMutableList()
        list.add(0, record)
        saveList(list.take(25))
    }

    fun deleteById(id: String) {
        val list = getAll().filter { it.id != id }
        saveList(list)
    }

    private fun saveList(list: List<ProjectRecord>) {
        val arr = JSONArray()
        for (p in list) {
            val o = JSONObject()
            o.put("id", p.id)
            o.put("title", p.title)
            o.put("masterGoal", p.masterGoal)
            o.put("modeName", p.modeName)
            o.put("updatedAt", p.updatedAt)
            o.put("cyclesCompleted", p.cyclesCompleted)
            o.put("status", p.status)
            o.put("latestSummary", p.latestSummary)

            val urlsObj = JSONObject()
            for ((k, v) in p.slotChatUrls) {
                urlsObj.put(k, v)
            }
            o.put("slotChatUrls", urlsObj)

            val sumArr = JSONArray()
            for (s in p.roundSummaries) {
                sumArr.put(s)
            }
            o.put("roundSummaries", sumArr)
            o.put("projectRules", p.projectRules)
            o.put("architectureBlueprint", p.architectureBlueprint)
            val rmArr = JSONArray()
            for (r in p.roadmapLines) {
                rmArr.put(r)
            }
            o.put("roadmapLines", rmArr)
            arr.put(o)
        }
        prefs.edit().putString(KEY_PROJECTS, arr.toString()).apply()
    }
}
