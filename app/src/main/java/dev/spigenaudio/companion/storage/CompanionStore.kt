package dev.spigenaudio.companion.storage

import android.content.Context
import dev.spigenaudio.companion.protocol.AncMode
import dev.spigenaudio.companion.protocol.AncScene
import dev.spigenaudio.companion.protocol.EqPreset
import dev.spigenaudio.companion.protocol.SpigenDeviceSpec
import dev.spigenaudio.companion.protocol.SupportedModels
import org.json.JSONArray

data class WidgetSnapshot(
    val isConnected: Boolean,
    val isConnecting: Boolean,
    val isHeadwear: Boolean,
    val modelTitle: String,
    val batteryText: String,
    val batteryLevel: Int?,
    val ancMode: AncMode,
    val ancScene: AncScene,
    val ancLevel: Int,
    val gamingMode: Boolean,
    val selectedPresetId: String,
    val activeEqLabel: String,
    val hasUnsavedEq: Boolean,
    val statusText: String,
)

class CompanionStore(context: Context) {
    private val prefs = context.getSharedPreferences("spigen_companion_prefs", Context.MODE_PRIVATE)

    fun getLastDeviceAddress(): String? = prefs.getString(KEY_LAST_ADDR, null)
    fun getLastDeviceName(): String? = prefs.getString(KEY_LAST_NAME, null)
    fun getLastVendorId(): Int? {
        val v = prefs.getInt(KEY_LAST_VENDOR, -1)
        return if (v > 0) v else null
    }

    fun saveLastDevice(address: String, name: String, vendorId: Int?) {
        prefs.edit().apply {
            putString(KEY_LAST_ADDR, address)
            putString(KEY_LAST_NAME, name)
            if (vendorId != null) putInt(KEY_LAST_VENDOR, vendorId) else remove(KEY_LAST_VENDOR)
        }.apply()
    }

    fun isAutoReconnectEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_RECONNECT, true)
    fun setAutoReconnectEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_RECONNECT, enabled).apply()
    }

    fun getSelectedPresetId(): String = prefs.getString(KEY_SELECTED_PRESET, "preset_default") ?: "preset_default"
    fun saveSelectedPresetId(id: String) {
        prefs.edit().putString(KEY_SELECTED_PRESET, id).apply()
    }

    fun getCustomPresets(): List<EqPreset> {
        val raw = prefs.getString(KEY_CUSTOM_PRESETS, null) ?: return emptyList()
        return runCatching { EqPreset.decodeList(raw) }.getOrDefault(emptyList())
    }

    fun saveCustomPresets(presets: List<EqPreset>) {
        prefs.edit().putString(KEY_CUSTOM_PRESETS, EqPreset.encodeList(presets)).apply()
    }

    fun getActiveSpec(): SpigenDeviceSpec =
        SupportedModels.specForVendorId(getLastVendorId()) ?: SupportedModels.SPEC_SA_HP_P10

    fun getAllEqPresets(spec: SpigenDeviceSpec? = null): List<EqPreset> {
        val activeSpec = spec ?: getActiveSpec()
        return activeSpec.builtInPresets + getCustomPresets()
    }

    fun getWidgetAncKeys(spec: SpigenDeviceSpec = getActiveSpec()): List<String> {
        val raw = prefs.getString(KEY_W_ANC_KEYS, null)
        val parsed = decodeStringList(raw).take(MAX_WIDGET_SLOTS)
        if (parsed.isNotEmpty()) return parsed
        return if (!spec.supportsMultiModeAncScenes || spec.supportedAncScenes.isEmpty()) {
            listOf("ANC", "TRANSPARENCY", "NORMAL")
        } else {
            val firstScene = spec.supportedAncScenes.first().name
            val secondScene = spec.supportedAncScenes.getOrNull(1)?.name
            listOfNotNull(firstScene, "TRANSPARENCY", "NORMAL", secondScene).take(MAX_WIDGET_SLOTS)
        }
    }

    fun saveWidgetAncKeys(keys: List<String>) {
        val clean = keys.distinct().take(MAX_WIDGET_SLOTS)
        prefs.edit().putString(KEY_W_ANC_KEYS, encodeStringList(clean)).apply()
    }

    fun getWidgetEqIds(spec: SpigenDeviceSpec = getActiveSpec()): List<String> {
        val all = getAllEqPresets(spec)
        val validIds = all.map { it.id }.toSet()
        val raw = prefs.getString(KEY_W_EQ_IDS, null)
        val parsed = decodeStringList(raw).filter { it in validIds }.distinct().take(MAX_WIDGET_SLOTS)
        if (parsed.isNotEmpty()) return parsed
        return all.take(MAX_WIDGET_SLOTS).map { it.id }
    }

    fun saveWidgetEqIds(ids: List<String>) {
        val clean = ids.distinct().take(MAX_WIDGET_SLOTS)
        prefs.edit().putString(KEY_W_EQ_IDS, encodeStringList(clean)).apply()
    }

    fun pinEqToWidget(presetId: String) {
        val current = getWidgetEqIds().toMutableList()
        if (presetId in current) return
        if (current.size >= MAX_WIDGET_SLOTS) {
            current[current.lastIndex] = presetId
        } else {
            current.add(presetId)
        }
        saveWidgetEqIds(current)
    }

    fun isWidgetEqPage(): Boolean = prefs.getBoolean(KEY_W_IS_EQ_PAGE, false)
    fun setWidgetEqPage(isEqPage: Boolean) {
        prefs.edit().putBoolean(KEY_W_IS_EQ_PAGE, isEqPage).apply()
    }

    fun saveWidgetSnapshot(snapshot: WidgetSnapshot) {
        prefs.edit()
            .putBoolean(KEY_W_CONN, snapshot.isConnected)
            .putBoolean(KEY_W_CONNECTING, snapshot.isConnecting)
            .putBoolean(KEY_W_IS_HEADWEAR, snapshot.isHeadwear)
            .putString(KEY_W_MODEL, snapshot.modelTitle)
            .putString(KEY_W_BAT, snapshot.batteryText)
            .putInt(KEY_W_BAT_NUM, snapshot.batteryLevel ?: -1)
            .putString(KEY_W_ANC, snapshot.ancMode.name)
            .putString(KEY_W_ANC_SCENE, snapshot.ancScene.name)
            .putInt(KEY_W_ANC_LVL, snapshot.ancLevel)
            .putBoolean(KEY_W_GAMING, snapshot.gamingMode)
            .putString(KEY_W_PRESET, snapshot.selectedPresetId)
            .putString(KEY_W_EQ_LABEL, snapshot.activeEqLabel)
            .putBoolean(KEY_W_UNSAVED, snapshot.hasUnsavedEq)
            .putString(KEY_W_STATUS, snapshot.statusText)
            .apply()
    }

    fun getWidgetSnapshot(): WidgetSnapshot {
        val ancName = prefs.getString(KEY_W_ANC, AncMode.NORMAL.name) ?: AncMode.NORMAL.name
        val sceneName = prefs.getString(KEY_W_ANC_SCENE, AncScene.ADAPTIVE.name) ?: AncScene.ADAPTIVE.name
        val batNum = prefs.getInt(KEY_W_BAT_NUM, -1)
        val spec = getActiveSpec()
        return WidgetSnapshot(
            isConnected = prefs.getBoolean(KEY_W_CONN, false),
            isConnecting = prefs.getBoolean(KEY_W_CONNECTING, false),
            isHeadwear = prefs.getBoolean(KEY_W_IS_HEADWEAR, spec.isHeadwear),
            modelTitle = prefs.getString(KEY_W_MODEL, getLastDeviceName() ?: spec.title) ?: spec.title,
            batteryText = prefs.getString(KEY_W_BAT, "--%") ?: "--%",
            batteryLevel = if (batNum in 0..100) batNum else null,
            ancMode = runCatching { AncMode.valueOf(ancName) }.getOrDefault(AncMode.NORMAL),
            ancScene = runCatching { AncScene.valueOf(sceneName) }.getOrDefault(AncScene.ADAPTIVE),
            ancLevel = prefs.getInt(KEY_W_ANC_LVL, 2),
            gamingMode = prefs.getBoolean(KEY_W_GAMING, false),
            selectedPresetId = prefs.getString(KEY_W_PRESET, getSelectedPresetId()) ?: "preset_default",
            activeEqLabel = prefs.getString(KEY_W_EQ_LABEL, "Default") ?: "Default",
            hasUnsavedEq = prefs.getBoolean(KEY_W_UNSAVED, false),
            statusText = prefs.getString(KEY_W_STATUS, "Tap to connect") ?: "Tap to connect",
        )
    }

    private fun encodeStringList(list: List<String>): String =
        JSONArray().apply { list.forEach { put(it) } }.toString()

    private fun decodeStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    companion object {
        const val MAX_WIDGET_SLOTS = 4

        private const val KEY_LAST_ADDR = "last_addr"
        private const val KEY_LAST_NAME = "last_name"
        private const val KEY_LAST_VENDOR = "last_vendor"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"
        private const val KEY_SELECTED_PRESET = "selected_preset"
        private const val KEY_CUSTOM_PRESETS = "custom_presets"

        private const val KEY_W_CONN = "w_conn"
        private const val KEY_W_CONNECTING = "w_connecting"
        private const val KEY_W_IS_HEADWEAR = "w_is_headwear"
        private const val KEY_W_MODEL = "w_model"
        private const val KEY_W_BAT = "w_bat"
        private const val KEY_W_BAT_NUM = "w_bat_num"
        private const val KEY_W_ANC = "w_anc"
        private const val KEY_W_ANC_SCENE = "w_anc_scene"
        private const val KEY_W_ANC_LVL = "w_anc_lvl"
        private const val KEY_W_GAMING = "w_gaming"
        private const val KEY_W_PRESET = "w_preset"
        private const val KEY_W_EQ_LABEL = "w_eq_label"
        private const val KEY_W_UNSAVED = "w_unsaved"
        private const val KEY_W_STATUS = "w_status"
        private const val KEY_W_IS_EQ_PAGE = "w_is_eq_page"
        private const val KEY_W_ANC_KEYS = "w_anc_keys"
        private const val KEY_W_EQ_IDS = "w_eq_ids"
    }
}
