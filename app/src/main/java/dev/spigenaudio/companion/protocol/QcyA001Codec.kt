package dev.spigenaudio.companion.protocol

import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.math.roundToInt

object QcyA001Constants {
    val SERVICE_UUID: UUID = UUID.fromString("0000a001-0000-1000-8000-00805f9b34fb")
    val CHAR_VERSION: UUID = UUID.fromString("00000007-0000-1000-8000-00805f9b34fb")
    val CHAR_BATTERY: UUID = UUID.fromString("00000008-0000-1000-8000-00805f9b34fb")
    val CHAR_RESET: UUID = UUID.fromString("0000000a-0000-1000-8000-00805f9b34fb")
    val CHAR_EQ: UUID = UUID.fromString("0000000b-0000-1000-8000-00805f9b34fb")
    val CHAR_BUTTON: UUID = UUID.fromString("0000000d-0000-1000-8000-00805f9b34fb")
    val CHAR_SETTING_WRITE: UUID = UUID.fromString("00001001-0000-1000-8000-00805f9b34fb")
    val CHAR_SETTING_NOTIFY: UUID = UUID.fromString("00001002-0000-1000-8000-00805f9b34fb")

    const val CMD_GAMING_MODE = 9
    const val CMD_NOISE_MODE = 12
    const val CMD_SLEEP_MODE = 16
    const val CMD_BALANCE = 22
    const val CMD_PAIR_NAME = 24
    const val CMD_REQUEST_DATA = 0xFE
}

data class A001SettingFrame(val cmdId: Int, val data: ByteArray)

data class A001Battery(
    val left: Int,
    val right: Int,
    val box: Int,
    val leftCharging: Boolean,
    val rightCharging: Boolean,
    val boxCharging: Boolean,
)

data class A001EqRead(val eqType: Int, val gains: List<Double>)

object QcyA001Codec {
    fun wrapSettingFrame(payload: ByteArray): ByteArray {
        val out = ByteArray(2 + payload.size)
        out[0] = 0xFF.toByte()
        out[1] = (payload.size and 0xFF).toByte()
        payload.copyInto(out, destinationOffset = 2)
        return out
    }

    fun parseSettingFrames(raw: ByteArray): List<A001SettingFrame> {
        val result = mutableListOf<A001SettingFrame>()
        if (raw.size < 4) return result
        val declaredLen = raw[1].toInt() and 0xFF
        if (raw.size != declaredLen + 2) return result

        var i = 2
        while (i + 2 <= raw.size) {
            val cmdId = raw[i].toInt() and 0xFF
            val len = raw[i + 1].toInt() and 0xFF
            i += 2
            if (i + len > raw.size) break
            result.add(A001SettingFrame(cmdId, raw.copyOfRange(i, i + len)))
            i += len
        }
        return result
    }

    fun parseBattery(raw: ByteArray): A001Battery? {
        if (raw.size < 3) return null
        val b0 = raw[0].toInt() and 0xFF
        val b1 = raw[1].toInt() and 0xFF
        val b2 = raw[2].toInt() and 0xFF
        return A001Battery(
            left = b0 and 0x7F,
            right = b1 and 0x7F,
            box = b2 and 0x7F,
            leftCharging = (b0 and 0x80) != 0,
            rightCharging = (b1 and 0x80) != 0,
            boxCharging = (b2 and 0x80) != 0,
        )
    }

    fun parseVersion(raw: ByteArray): String {
        if (raw.isEmpty()) return "—"
        val ascii = String(raw, StandardCharsets.UTF_8).replace("\u0000", "").trim()
        if (ascii.contains(".")) return ascii
        if (raw.size >= 2) {
            val v2 = if (raw.size > 2) raw[2].toInt() and 0xFF else 0
            return "${raw[0].toInt() and 0xFF}.${raw[1].toInt() and 0xFF}.$v2"
        }
        return "—"
    }

    fun buildEqWrite(eqType: Int, gains: List<Double>): ByteArray {
        val out = ByteArray(11)
        out[0] = (eqType and 0xFF).toByte()
        for (i in 0 until 10) {
            val g = if (i < gains.size) gains[i].roundToInt().coerceIn(-12, 12) else 0
            out[1 + i] = (g and 0xFF).toByte()
        }
        return out
    }

    fun parseEqRead(raw: ByteArray): A001EqRead? {
        if (raw.isEmpty()) return null
        val eqType = raw[0].toInt() and 0xFF
        val gains = MutableList(10) { 0.0 }
        for (i in 1 until raw.size) {
            if (i - 1 >= 10) break
            val signed = raw[i].toInt() // signed byte -128..127 in Kotlin!
            gains[i - 1] = signed.toDouble().coerceIn(-8.0, 8.0)
        }
        return A001EqRead(eqType, gains)
    }

    fun parseButtonMappings(raw: ByteArray): Map<Int, Int> {
        val map = mutableMapOf<Int, Int>()
        var i = 0
        while (i + 1 < raw.size) {
            map[raw[i].toInt() and 0xFF] = raw[i + 1].toInt() and 0xFF
            i += 2
        }
        return map
    }

    fun buildButtonMappings(map: Map<Int, Int>): ByteArray {
        val out = ByteArray(map.size * 2)
        var i = 0
        for ((k, v) in map) {
            out[i++] = (k and 0xFF).toByte()
            out[i++] = (v and 0xFF).toByte()
        }
        return out
    }
}
