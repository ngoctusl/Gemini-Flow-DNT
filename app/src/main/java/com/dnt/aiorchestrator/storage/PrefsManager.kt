package com.dnt.aiorchestrator.storage

import android.content.Context
import android.content.SharedPreferences
import com.dnt.aiorchestrator.model.AiProviderPreset
import com.dnt.aiorchestrator.model.AiSlot
import com.dnt.aiorchestrator.model.PreferredGeminiModel
import com.dnt.aiorchestrator.model.PreferredWebMode
import com.dnt.aiorchestrator.model.SlotProfileConfig
import com.dnt.aiorchestrator.model.SlotWorkStyle
import com.dnt.aiorchestrator.model.WorkMode

class PrefsManager(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("ai_orchestrator_prefs", Context.MODE_PRIVATE)

    companion object {
        const val DEFAULT_GEMINI_URL = "https://gemini.google.com/app"

        val PROVIDER_PRESETS: List<AiProviderPreset> = listOf(
            AiProviderPreset("Gemini (Profile độc lập)", "https://gemini.google.com/app"),
            AiProviderPreset("Gemini — Tài khoản /u/0", "https://gemini.google.com/u/0/app"),
            AiProviderPreset("Gemini — Tài khoản /u/1", "https://gemini.google.com/u/1/app"),
            AiProviderPreset("Gemini — Tài khoản /u/2", "https://gemini.google.com/u/2/app"),
            AiProviderPreset("ChatGPT (OpenAI)", "https://chatgpt.com/"),
            AiProviderPreset("Claude (Anthropic)", "https://claude.ai/new"),
            AiProviderPreset("DeepSeek Chat", "https://chat.deepseek.com/"),
            AiProviderPreset("Grok (xAI)", "https://grok.com/")
        )
    }

    var activeSlotCount: Int
        get() = prefs.getInt("active_slot_count", 3).coerceIn(3, 12)
        set(value) = prefs.edit().putInt("active_slot_count", value.coerceIn(3, 12)).apply()

    var managerSlotIndex: Int
        get() = prefs.getInt("manager_slot_index", 0).coerceIn(0, 2)
        set(value) {
            val v = value.coerceIn(0, 2)
            if (v == coderSlotIndex) {
                prefs.edit().putInt("coder_slot_index", managerSlotIndex).apply()
            }
            prefs.edit().putInt("manager_slot_index", v).apply()
        }

    var coderSlotIndex: Int
        get() = prefs.getInt("coder_slot_index", 1).coerceIn(0, 2)
        set(value) {
            val v = value.coerceIn(0, 2)
            if (v == managerSlotIndex) {
                prefs.edit().putInt("manager_slot_index", coderSlotIndex).apply()
            }
            prefs.edit().putInt("coder_slot_index", v).apply()
        }

    fun getManagerSlot(): AiSlot = AiSlot.entries[managerSlotIndex]

    fun getCoderSlot(): AiSlot = AiSlot.entries[coderSlotIndex]

    fun getActiveSlots(): List<AiSlot> = AiSlot.entries.take(activeSlotCount)

    fun getSpecialistSlots(): List<AiSlot> {
        val manager = getManagerSlot()
        val coder = getCoderSlot()
        return getActiveSlots().filter { it != manager && it != coder }
    }

    fun getRoleDisplayName(slot: AiSlot): String {
        val manager = getManagerSlot()
        val coder = getCoderSlot()
        return when (slot) {
            manager -> "${slot.shortLabel} (Tổng hợp)"
            coder -> "${slot.shortLabel} (Code)"
            else -> {
                val specIdx = getSpecialistSlots().indexOf(slot)
                if (specIdx >= 0) "${slot.shortLabel} (CG ${specIdx + 1})" else slot.shortLabel
            }
        }
    }

    var workMode: WorkMode
        get() {
            val saved = prefs.getString("work_mode", WorkMode.NEW_PROJECT.name)
            return if (saved == WorkMode.CONTINUE_EXISTING.name) WorkMode.CONTINUE_EXISTING else WorkMode.NEW_PROJECT
        }
        set(value) = prefs.edit().putString("work_mode", value.name).apply()

    fun getUrlForSlot(slot: AiSlot): String {
        return prefs.getString("url_slot_${slot.index}", DEFAULT_GEMINI_URL) ?: DEFAULT_GEMINI_URL
    }

    fun setUrlForSlot(slot: AiSlot, url: String) {
        val clean = url.trim().ifEmpty { getUrlForSlot(slot) }
        prefs.edit().putString("url_slot_${slot.index}", clean).apply()
    }

    fun getSlotConfig(slot: AiSlot): SlotProfileConfig {
        val defaultStyle = when (slot) {
            getManagerSlot() -> SlotWorkStyle.TASK_STRUCTURED
            getCoderSlot() -> SlotWorkStyle.CODE_CLEAN
            AiSlot.SLOT_4 -> SlotWorkStyle.UI_MINIMAL
            AiSlot.SLOT_6, AiSlot.SLOT_8, AiSlot.SLOT_10, AiSlot.SLOT_12 -> SlotWorkStyle.TASK_STRUCTURED
            else -> SlotWorkStyle.CHAT_DEEP
        }
        val styleName = prefs.getString("style_slot_${slot.index}", defaultStyle.name) ?: defaultStyle.name
        val style = SlotWorkStyle.entries.firstOrNull { it.name == styleName } ?: defaultStyle

        val modelName = prefs.getString("model_slot_${slot.index}", PreferredGeminiModel.NEON.name)
            ?: PreferredGeminiModel.NEON.name
        val geminiModel = PreferredGeminiModel.entries.firstOrNull { it.name == modelName }
            ?: PreferredGeminiModel.NEON

        val modeName = prefs.getString("webmode_slot_${slot.index}", PreferredWebMode.DEFAULT.name)
            ?: PreferredWebMode.DEFAULT.name
        val webMode = PreferredWebMode.entries.firstOrNull { it.name == modeName }
            ?: PreferredWebMode.DEFAULT

        val note = prefs.getString("note_slot_${slot.index}", "") ?: ""
        return SlotProfileConfig(
            url = getUrlForSlot(slot),
            workStyle = style,
            geminiModel = geminiModel,
            webMode = webMode,
            customNote = note
        )
    }

    fun saveSlotConfig(slot: AiSlot, config: SlotProfileConfig) {
        setUrlForSlot(slot, config.url)
        prefs.edit()
            .putString("style_slot_${slot.index}", config.workStyle.name)
            .putString("model_slot_${slot.index}", config.geminiModel.name)
            .putString("webmode_slot_${slot.index}", config.webMode.name)
            .putString("note_slot_${slot.index}", config.customNote.trim())
            .apply()
    }

    var maxCycles: Int
        get() = prefs.getInt("max_cycles", 5).coerceIn(1, 50)
        set(value) = prefs.edit().putInt("max_cycles", value.coerceIn(1, 50)).apply()

    var runFullCycles: Boolean
        get() = prefs.getBoolean("run_full_cycles", true)
        set(value) = prefs.edit().putBoolean("run_full_cycles", value).apply()

    var autoExportZipToDownload: Boolean
        get() = prefs.getBoolean("auto_export_zip_download", true)
        set(value) = prefs.edit().putBoolean("auto_export_zip_download", value).apply()

    var stableSeconds: Int
        get() = prefs.getInt("stable_seconds", 5).coerceIn(3, 20)
        set(value) = prefs.edit().putInt("stable_seconds", value.coerceIn(3, 20)).apply()

    var autoUpdateEnabled: Boolean
        get() = prefs.getBoolean("auto_update_enabled", true)
        set(value) = prefs.edit().putBoolean("auto_update_enabled", value).apply()

    var maxRetries: Int
        get() = prefs.getInt("max_retries", 2).coerceIn(0, 4)
        set(value) = prefs.edit().putInt("max_retries", value.coerceIn(0, 4)).apply()

    var lastProjectRules: String
        get() = prefs.getString("last_project_rules", "") ?: ""
        set(value) = prefs.edit().putString("last_project_rules", value.trim()).apply()
}
