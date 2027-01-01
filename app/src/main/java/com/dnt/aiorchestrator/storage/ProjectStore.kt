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
                out.add(
                    ProjectRecord(
                        id = o.optString("id", ""),
                        title = o.optString("title", "Dự án"),
                        masterGoal = o.optString("masterGoal", ""),
                        modeName = o.optString("modeName", ""),
                        updatedAt = o.optString("updatedAt", ""),
                        cyclesCompleted = o.optInt("cyclesCompleted", 0),
                        status = o.optString("status", ""),
                        latestSummary = o.optString("latestSummary", "")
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
        val trimmed = list.take(25)
        val arr = JSONArray()
        for (p in trimmed) {
            val o = JSONObject()
            o.put("id", p.id)
            o.put("title", p.title)
            o.put("masterGoal", p.masterGoal)
            o.put("modeName", p.modeName)
            o.put("updatedAt", p.updatedAt)
            o.put("cyclesCompleted", p.cyclesCompleted)
            o.put("status", p.status)
            o.put("latestSummary", p.latestSummary)
            arr.put(o)
        }
        prefs.edit().putString(KEY_PROJECTS, arr.toString()).apply()
    }

    fun deleteById(id: String) {
        val list = getAll().filter { it.id != id }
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
            arr.put(o)
        }
        prefs.edit().putString(KEY_PROJECTS, arr.toString()).apply()
    }
}
