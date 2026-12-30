package dev.spigenaudio.companion.protocol

import org.json.JSONArray
import org.json.JSONObject

enum class SpigenModelId(val code: String) {
    SA_HP_P10("SA-HP P10"),
    SA_TW_S10("SA-TW S10"),
    SA_TW_P20("SA-TW P20"),
    SA_TW_P10("SA-TW P10"),
}

enum class SpigenProtocolType {
    JIELI_RCSP_A002,
    QCY_WUQI_A001,
}

enum class AncMode(val label: String) {
    ANC("ANC"),
    TRANSPARENCY("Transp"),
    NORMAL("Normal"),
}

enum class AncScene(
    val sceneId: Int,
    val label: String,
    val hasStrengthLevels: Boolean,
    val defaultLevel: Int,
    val a001BaseCmd: Int,
) {
    ADAPTIVE(5, "Adaptive", false, 0, 0),
    NOISY(1, "Noisy", true, 2, 97),
    COMMUTING(2, "Commute", true, 2, 81),
    INDOOR(3, "Indoor", true, 2, 65),
    ANTI_WIND(4, "Wind", false, 0, 113);

    companion object {
        fun fromSceneId(id: Int): AncScene = entries.firstOrNull { it.sceneId == id } ?: ADAPTIVE
    }
}

data class EqPreset(
    val id: String,
    val name: String,
    val freqs: List<Int>,
    val gains: List<Double>,
    val qs: List<Double>,
    val masterGain: Double,
    val isBuiltIn: Boolean = false,
    val protocolIndex: Int = 255,
) {
    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("freqs", JSONArray(freqs))
        put("gains", JSONArray(gains))
        put("qs", JSONArray(qs))
        put("masterGain", masterGain)
        put("isBuiltIn", isBuiltIn)
        put("protocolIndex", protocolIndex)
    }

    companion object {
        fun fromJsonObject(obj: JSONObject): EqPreset {
            val fArr = obj.optJSONArray("freqs") ?: JSONArray()
            val gArr = obj.optJSONArray("gains") ?: JSONArray()
            val qArr = obj.optJSONArray("qs") ?: JSONArray()
            return EqPreset(
                id = obj.optString("id"),
                name = obj.optString("name", "Custom"),
                freqs = List(fArr.length()) { fArr.optInt(it) },
                gains = List(gArr.length()) { gArr.optDouble(it, 0.0) },
                qs = List(qArr.length()) { qArr.optDouble(it, 1.0) },
                masterGain = obj.optDouble("masterGain", 0.0),
                isBuiltIn = obj.optBoolean("isBuiltIn", false),
                protocolIndex = obj.optInt("protocolIndex", 255),
            )
        }

        fun encodeList(list: List<EqPreset>): String =
            JSONArray().apply { list.forEach { put(it.toJsonObject()) } }.toString()

        fun decodeList(raw: String): List<EqPreset> {
            if (raw.isBlank()) return emptyList()
            val arr = JSONArray(raw)
            return List(arr.length()) { fromJsonObject(arr.getJSONObject(it)) }
        }
    }
}

data class SpigenDeviceSpec(
    val modelId: SpigenModelId,
    val title: String,
    val vendorId: Int,
    val protocol: SpigenProtocolType,
    val isHeadwear: Boolean,
    val builtInPresets: List<EqPreset>,
    val eqFreqs: List<Int>,
    val eqFreqLabels: List<String>,
    val eqDefaultQs: List<Double>,
    val supportsMultiModeAncScenes: Boolean,
    val supportedAncScenes: List<AncScene>,
    val supportsSleepMode: Boolean,
)

/**
 * Registry of strictly the 4 official Spigen Audio devices (CompanyID = 21036).
 * Non-Spigen devices are intentionally rejected so EQ/controls only operate on supported models.
 */
object SupportedModels {
    const val SPIGEN_COMPANY_ID = 21036
    const val QCY_COMPANY_ID = 21020

    const val VENDOR_SA_HP_P10 = 16762
    const val VENDOR_SA_TW_S10 = 18297
    const val VENDOR_SA_TW_P20 = 19788
    const val VENDOR_SA_TW_P10 = 19789

    val SA_HP_P10_FREQS = listOf(60, 220, 500, 1000, 2000, 2500, 5000, 7500, 12000, 16000)
    val SA_HP_P10_LABELS = listOf("60", "220", "500", "1k", "2k", "2.5k", "5k", "7.5k", "12k", "16k")
    val SA_HP_P10_QS = listOf(0.4, 1.2, 1.5, 1.5, 1.2, 0.8, 1.2, 1.2, 1.2, 1.2)

    val SA_TW_S10_FREQS = listOf(30, 60, 200, 300, 500, 1800, 2600, 6500, 12000, 16000)
    val SA_TW_S10_LABELS = listOf("30", "60", "200", "300", "500", "1.8k", "2.6k", "6.5k", "12k", "16k")
    val SA_TW_S10_QS = listOf(1.0, 1.0, 1.5, 1.5, 1.5, 1.2, 0.7, 0.7, 0.7, 0.7)

    val SA_TW_P10_FREQS = listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
    val SA_TW_P10_LABELS = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")

    private val PRESET_FREQS_7 = listOf(60, 220, 500, 1000, 2000, 2500, 7500)

    val RCSP_BUILT_IN_PRESETS = listOf(
        EqPreset("preset_default", "Default", PRESET_FREQS_7, listOf(4.0, -10.0, 1.0, -1.0, 2.0, 3.5, 3.0), listOf(0.4, 1.2, 1.5, 1.5, 1.2, 0.8, 1.2), -5.5, true, 1),
        EqPreset("preset_pop", "Pop", PRESET_FREQS_7, listOf(-2.0, -10.0, 1.0, -1.0, 2.0, 3.5, 3.0), listOf(0.4, 1.2, 1.5, 1.5, 1.2, 0.8, 1.2), -5.5, true, 2),
        EqPreset("preset_bass", "Bass", PRESET_FREQS_7, listOf(6.0, -3.5, 1.0, -1.0, -3.5, 0.0, -4.0), listOf(0.4, 1.2, 1.5, 1.5, 0.9, 0.7, 0.5), -5.0, true, 3),
        EqPreset("preset_rock", "Rock", PRESET_FREQS_7, listOf(5.5, -10.0, 0.0, -1.0, 1.5, 3.5, 3.0), listOf(0.4, 0.7, 0.7, 1.5, 0.7, 0.8, 0.7), -5.5, true, 4),
        EqPreset("preset_soft", "Soft", PRESET_FREQS_7, listOf(0.0, -10.0, 1.0, -1.0, 2.0, 2.0, 2.0), listOf(0.7, 1.2, 1.5, 1.5, 1.2, 0.8, 1.2), -5.5, true, 5),
        EqPreset("preset_classic", "Classic", PRESET_FREQS_7, listOf(5.0, -5.0, 1.0, 0.0, 2.0, 2.0, 3.0), listOf(0.4, 1.5, 1.5, 0.7, 1.2, 0.8, 1.2), -5.5, true, 6),
    )

    val A001_BUILT_IN_PRESETS = listOf(
        EqPreset("preset_default", "Default", SA_TW_P10_FREQS, listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), SA_HP_P10_QS, 0.0, true, 1),
        EqPreset("preset_pop", "Pop", SA_TW_P10_FREQS, listOf(-6.0, 5.0, -3.0, -2.0, 5.0, 4.0, -4.0, -3.0, 6.0, 4.0), SA_HP_P10_QS, 0.0, true, 2),
        EqPreset("preset_bass", "Bass", SA_TW_P10_FREQS, listOf(6.0, 5.0, 4.0, 3.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), SA_HP_P10_QS, 0.0, true, 3),
        EqPreset("preset_rock", "Rock", SA_TW_P10_FREQS, listOf(5.0, 4.0, 2.0, 1.0, -3.0, -4.0, 2.0, 1.0, 4.0, 5.0), SA_HP_P10_QS, 0.0, true, 4),
        EqPreset("preset_soft", "Soft", SA_TW_P10_FREQS, listOf(5.0, -5.0, -4.0, -4.0, 3.0, 2.0, 4.0, 4.0, 0.0, 0.0), SA_HP_P10_QS, 0.0, true, 5),
        EqPreset("preset_classic", "Classic", SA_TW_P10_FREQS, listOf(5.0, 5.0, 1.0, 2.0, -1.0, 1.0, -4.0, -6.0, -7.0, -8.0), SA_HP_P10_QS, 0.0, true, 6),
    )

    val SPEC_SA_HP_P10 = SpigenDeviceSpec(
        modelId = SpigenModelId.SA_HP_P10,
        title = "SA-HP P10",
        vendorId = VENDOR_SA_HP_P10,
        protocol = SpigenProtocolType.JIELI_RCSP_A002,
        isHeadwear = true,
        builtInPresets = RCSP_BUILT_IN_PRESETS,
        eqFreqs = SA_HP_P10_FREQS,
        eqFreqLabels = SA_HP_P10_LABELS,
        eqDefaultQs = SA_HP_P10_QS,
        supportsMultiModeAncScenes = true,
        supportedAncScenes = listOf(AncScene.ADAPTIVE, AncScene.NOISY, AncScene.COMMUTING, AncScene.INDOOR, AncScene.ANTI_WIND),
        supportsSleepMode = false,
    )

    val SPEC_SA_TW_S10 = SpigenDeviceSpec(
        modelId = SpigenModelId.SA_TW_S10,
        title = "SA-TW S10",
        vendorId = VENDOR_SA_TW_S10,
        protocol = SpigenProtocolType.JIELI_RCSP_A002,
        isHeadwear = false,
        builtInPresets = RCSP_BUILT_IN_PRESETS,
        eqFreqs = SA_TW_S10_FREQS,
        eqFreqLabels = SA_TW_S10_LABELS,
        eqDefaultQs = SA_TW_S10_QS,
        supportsMultiModeAncScenes = false,
        supportedAncScenes = emptyList(),
        supportsSleepMode = true,
    )

    val SPEC_SA_TW_P20 = SpigenDeviceSpec(
        modelId = SpigenModelId.SA_TW_P20,
        title = "SA-TW P20",
        vendorId = VENDOR_SA_TW_P20,
        protocol = SpigenProtocolType.QCY_WUQI_A001,
        isHeadwear = false,
        builtInPresets = A001_BUILT_IN_PRESETS,
        eqFreqs = SA_TW_P10_FREQS,
        eqFreqLabels = SA_TW_P10_LABELS,
        eqDefaultQs = SA_HP_P10_QS,
        supportsMultiModeAncScenes = true,
        supportedAncScenes = listOf(AncScene.NOISY, AncScene.COMMUTING, AncScene.INDOOR),
        supportsSleepMode = true,
    )

    val SPEC_SA_TW_P10 = SpigenDeviceSpec(
        modelId = SpigenModelId.SA_TW_P10,
        title = "SA-TW P10",
        vendorId = VENDOR_SA_TW_P10,
        protocol = SpigenProtocolType.QCY_WUQI_A001,
        isHeadwear = false,
        builtInPresets = A001_BUILT_IN_PRESETS,
        eqFreqs = SA_TW_P10_FREQS,
        eqFreqLabels = SA_TW_P10_LABELS,
        eqDefaultQs = SA_HP_P10_QS,
        supportsMultiModeAncScenes = true,
        supportedAncScenes = listOf(AncScene.NOISY, AncScene.COMMUTING, AncScene.INDOOR, AncScene.ANTI_WIND),
        supportsSleepMode = true,
    )

    val ALL_MODELS = listOf(SPEC_SA_HP_P10, SPEC_SA_TW_P10, SPEC_SA_TW_P20, SPEC_SA_TW_S10)

    fun specForVendorId(vendorId: Int?): SpigenDeviceSpec? =
        if (vendorId == null) null else ALL_MODELS.firstOrNull { it.vendorId == vendorId }

    fun matchSupportedSpec(
        vendorId: Int? = null,
        deviceName: String? = null,
        companyId: Int? = null,
    ): SpigenDeviceSpec? {
        if (vendorId != null) {
            return specForVendorId(vendorId)
        }
        val lower = deviceName.orEmpty().trim().lowercase()
        return when {
            lower.contains("sa-hp p10") || lower.contains("sa_hp_p10") || lower.contains("sa-hp") -> SPEC_SA_HP_P10
            lower.contains("sa-tw s10") || lower.contains("sa_tw_s10") || lower.contains("tw s10") -> SPEC_SA_TW_S10
            lower.contains("sa-tw p20") || lower.contains("sa_tw_p20") || lower.contains("tw p20") -> SPEC_SA_TW_P20
            lower.contains("sa-tw p10") || lower.contains("sa_tw_p10") || lower.contains("tw p10") -> SPEC_SA_TW_P10
            companyId == SPIGEN_COMPANY_ID -> SPEC_SA_HP_P10
            else -> null
        }
    }

    fun inferFallbackAfterGattVerify(
        vendorId: Int?,
        deviceName: String?,
        protocol: SpigenProtocolType,
    ): SpigenDeviceSpec? {
        matchSupportedSpec(vendorId = vendorId, deviceName = deviceName)?.let { return it }
        val lower = deviceName.orEmpty().lowercase()
        if (lower.contains("spigen")) {
            return if (protocol == SpigenProtocolType.QCY_WUQI_A001) SPEC_SA_TW_P10 else SPEC_SA_HP_P10
        }
        return null
    }
}
