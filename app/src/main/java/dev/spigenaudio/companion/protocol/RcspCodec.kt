package dev.spigenaudio.companion.protocol

import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

object RcspConstants {
    val SERVICE_UUID: UUID = UUID.fromString("0000a002-0000-1000-8000-00805f9b34fb")
    val WRITE_CHAR_UUID: UUID = UUID.fromString("00000001-0000-1000-8000-00805f9b34fb")
    val NOTIFY_CHAR_UUID: UUID = UUID.fromString("00000002-0000-1000-8000-00805f9b34fb")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val OP_GET_TARGET_INFO = 3
    const val OP_ADV_SET_INFO = 192
    const val OP_ADV_GET_INFO = 193
    const val OP_ADV_DEVICE_NOTIFY = 194
    const val OP_ADV_DEV_REQUEST_OP = 196
    const val OP_CUSTOM = 255

    const val CUSTOM_CMD_POWER_OFF = 20
    const val CUSTOM_CMD_ANC_SCENE = 23
    const val CUSTOM_CMD_EQ6 = 32
    const val CUSTOM_CMD_EQ7 = 34
}

data class RcspPacket(
    val isCommand: Boolean,
    val hasResponse: Boolean,
    val opCode: Int,
    val opCodeSn: Int,
    val status: Int = 0,
    val data: ByteArray,
)

data class RcspAdvInfo(
    var leftBattery: Int? = null,
    var leftCharging: Boolean = false,
    var rightBattery: Int? = null,
    var rightCharging: Boolean = false,
    var boxBattery: Int? = null,
    var boxCharging: Boolean = false,
    var deviceName: String? = null,
    val keyMappings: MutableMap<Int, Int> = mutableMapOf(),
    var gamingMode: Boolean? = null,
    var sleepMode: Boolean? = null,
    var volumeBalance: Int? = null,
    var noiseMode: Int? = null,
)

data class RcspEqReadResult(
    val protocolCmd: Int,
    val index: Int,
    val masterGain: Double,
    val freqs: List<Int>,
    val gains: List<Double>,
    val qs: List<Double>,
)

data class RcspTargetInfo(
    val firmwareVersion: String?,
    val battery: Int?,
    val name: String?,
)

/**
 * Reassembles chunked BLE notification streams into complete FE DC BA ... EF RCSP frames.
 */
class RcspFramer {
    private val buffer = ArrayList<Byte>(256)

    fun reset() = buffer.clear()

    fun feed(chunk: ByteArray): List<RcspPacket> {
        for (b in chunk) buffer.add(b)
        val packets = mutableListOf<RcspPacket>()

        while (buffer.size >= 8) {
            val start = findHeader()
            if (start < 0) {
                if (buffer.size > 2) {
                    val keep1 = buffer[buffer.size - 2]
                    val keep2 = buffer[buffer.size - 1]
                    buffer.clear()
                    buffer.add(keep1)
                    buffer.add(keep2)
                }
                break
            }
            if (start > 0) {
                repeat(start) { buffer.removeAt(0) }
            }
            if (buffer.size < 8) break

            val flags = buffer[3].toInt() and 0xFF
            val opCode = buffer[4].toInt() and 0xFF
            val paramLen = ((buffer[5].toInt() and 0xFF) shl 8) or (buffer[6].toInt() and 0xFF)
            if (paramLen > 600) {
                buffer.removeAt(0)
                continue
            }

            val frameLen = 7 + paramLen + 1
            if (buffer.size < frameLen) break

            if ((buffer[7 + paramLen].toInt() and 0xFF) != 0xEF) {
                buffer.removeAt(0)
                continue
            }

            val isCommand = (flags and 0x80) != 0
            val hasResponse = (flags and 0x40) != 0
            val rawParam = ByteArray(paramLen) { idx -> buffer[7 + idx] }
            repeat(frameLen) { buffer.removeAt(0) }

            if (isCommand) {
                val sn = if (rawParam.isNotEmpty()) rawParam[0].toInt() and 0xFF else 0
                val offset = if (opCode == 1 && rawParam.size >= 2) 2 else 1
                val payload = if (rawParam.size > offset) rawParam.copyOfRange(offset, rawParam.size) else ByteArray(0)
                packets.add(RcspPacket(true, hasResponse, opCode, sn, 0, payload))
            } else {
                val status = if (rawParam.isNotEmpty()) rawParam[0].toInt() and 0xFF else 0
                val sn = if (rawParam.size >= 2) rawParam[1].toInt() and 0xFF else 0
                val offset = if (opCode == 1 && rawParam.size >= 3) 3 else 2
                val payload = if (rawParam.size > offset) rawParam.copyOfRange(offset, rawParam.size) else ByteArray(0)
                packets.add(RcspPacket(false, hasResponse, opCode, sn, status, payload))
            }
        }
        return packets
    }

    private fun findHeader(): Int {
        for (i in 0..buffer.size - 3) {
            if ((buffer[i].toInt() and 0xFF) == 0xFE &&
                (buffer[i + 1].toInt() and 0xFF) == 0xDC &&
                (buffer[i + 2].toInt() and 0xFF) == 0xBA
            ) {
                return i
            }
        }
        return -1
    }
}

object RcspCodec {
    private val snCounter = AtomicInteger(1)

    fun nextSn(): Int {
        val v = snCounter.updateAndGet { cur ->
            val next = (cur + 1) and 0xFF
            if (next == 0) 1 else next
        }
        return v
    }

    private fun buildFrame(flags: Int, opCode: Int, rawParam: ByteArray): ByteArray {
        val paramLen = rawParam.size
        val out = ByteArray(8 + paramLen)
        out[0] = 0xFE.toByte()
        out[1] = 0xDC.toByte()
        out[2] = 0xBA.toByte()
        out[3] = (flags and 0xFF).toByte()
        out[4] = (opCode and 0xFF).toByte()
        out[5] = ((paramLen ushr 8) and 0xFF).toByte()
        out[6] = (paramLen and 0xFF).toByte()
        rawParam.copyInto(out, destinationOffset = 7)
        out[out.lastIndex] = 0xEF.toByte()
        return out
    }

    fun packCommand(
        opCode: Int,
        sn: Int,
        paramData: ByteArray = ByteArray(0),
        hasResponse: Boolean = true,
    ): ByteArray {
        val rawParam = ByteArray(1 + paramData.size)
        rawParam[0] = (sn and 0xFF).toByte()
        if (paramData.isNotEmpty()) paramData.copyInto(rawParam, destinationOffset = 1)
        val flags = 0x80 or if (hasResponse) 0x40 else 0x00
        return buildFrame(flags, opCode, rawParam)
    }

    fun packResponse(
        opCode: Int,
        sn: Int,
        status: Int = 0,
        paramData: ByteArray = ByteArray(0),
    ): ByteArray {
        val rawParam = ByteArray(2 + paramData.size)
        rawParam[0] = (status and 0xFF).toByte()
        rawParam[1] = (sn and 0xFF).toByte()
        if (paramData.isNotEmpty()) paramData.copyInto(rawParam, destinationOffset = 2)
        return buildFrame(0x00, opCode, rawParam)
    }

    fun buildGetTargetInfoParam(mask: Int = -1): ByteArray = byteArrayOf(
        ((mask ushr 24) and 0xFF).toByte(),
        ((mask ushr 16) and 0xFF).toByte(),
        ((mask ushr 8) and 0xFF).toByte(),
        (mask and 0xFF).toByte(),
        0x00,
    )

    fun buildGetAdvInfoParam(mask: Int = -1): ByteArray = byteArrayOf(
        ((mask ushr 24) and 0xFF).toByte(),
        ((mask ushr 16) and 0xFF).toByte(),
        ((mask ushr 8) and 0xFF).toByte(),
        (mask and 0xFF).toByte(),
    )

    fun buildSetAdvLtvParam(type: Int, value: ByteArray): ByteArray {
        val out = ByteArray(2 + value.size)
        out[0] = ((value.size + 1) and 0xFF).toByte()
        out[1] = (type and 0xFF).toByte()
        value.copyInto(out, destinationOffset = 2)
        return out
    }

    fun buildAncSceneCustomParam(mode: Int, scene: Int, level: Int): ByteArray = byteArrayOf(
        RcspConstants.CUSTOM_CMD_ANC_SCENE.toByte(),
        3,
        (mode and 0xFF).toByte(),
        (scene and 0xFF).toByte(),
        (level and 0xFF).toByte(),
    )

    fun buildReadCustomParam(cmdId: Int): ByteArray = byteArrayOf(
        0xFE.toByte(),
        0x01,
        (cmdId and 0xFF).toByte(),
    )

    fun buildPowerOffTimerParam(minutes: Int): ByteArray = byteArrayOf(
        RcspConstants.CUSTOM_CMD_POWER_OFF.toByte(),
        4,
        (minutes and 0xFF).toByte(),
        ((minutes ushr 8) and 0xFF).toByte(),
        0,
        0,
    )

    fun toSigned16(lo: Int, hi: Int): Int {
        val v = (lo and 0xFF) or ((hi and 0xFF) shl 8)
        return if ((v and 0x8000) != 0) v - 0x10000 else v
    }

    /**
     * Computes an anti-clipping pre-amp gain using biquad peaking response sums.
     */
    fun computeSafeMasterGain(
        freqs: List<Int>,
        gains: List<Double>,
        qs: List<Double>,
        baseMasterGain: Double = 0.0,
        volumeLevel: Double = 8.0,
    ): Double {
        val fs = 44100.0
        val steps = 3997 // 20 Hz .. 20000 Hz in 5 Hz steps
        val totalDb = DoubleArray(steps)
        val count = min(freqs.size, min(gains.size, qs.size))

        for (b in 0 until count) {
            val f0 = freqs[b].toDouble()
            val q = qs[b]
            val gain = gains[b]
            if (f0 <= 0.0 || q <= 0.0 || gain == 0.0) continue

            val w0 = 2.0 * Math.PI * f0 / fs
            val sinW0 = sin(w0)
            val cosW0 = cos(w0)
            val alpha = sinW0 / (2.0 * q)
            val a = 10.0.pow(gain / 40.0)

            val b0 = 1.0 + alpha * a
            val b1 = -2.0 * cosW0
            val b2 = 1.0 - alpha * a
            val a0 = 1.0 + alpha / a
            val a1 = -2.0 * cosW0
            val a2 = 1.0 - alpha / a

            for (i in 0 until steps) {
                val f = 20.0 + i * 5.0
                val omega = ((f * 20000.0 + 1.0) * Math.PI) / (fs * 10000.0)
                val cos1 = cos(omega)
                val sin1 = -sin(omega)
                val cos2 = cos1 * cos1 - sin1 * sin1
                val sin2 = 2.0 * sin1 * cos1

                val numRe = b0 + b1 * cos1 + b2 * cos2
                val numIm = b1 * sin1 + b2 * sin2
                val denRe = a0 + a1 * cos1 + a2 * cos2
                val denIm = a1 * sin1 + a2 * sin2
                val denMagSq = denRe * denRe + denIm * denIm
                if (denMagSq <= 0.0) continue

                val mag = sqrt((numRe * numRe + numIm * numIm) / denMagSq)
                if (mag > 0.0) {
                    totalDb[i] += log10(mag) * 20.0
                }
            }
        }

        var peakDb = 0.0
        var peakFreq = 0
        for (i in 0 until steps) {
            if (peakDb < totalDb[i]) {
                peakDb = totalDb[i]
                peakFreq = i * 5
            }
        }

        val d = peakDb + 0.5
        if (d > volumeLevel && peakFreq < 1500) {
            return baseMasterGain + (volumeLevel - d)
        }
        if (d > volumeLevel + 4.0 && peakFreq >= 1500) {
            return baseMasterGain + (volumeLevel + 4.0 - d)
        }
        return baseMasterGain
    }

    fun buildEqParametricPayload(
        cmdId: Int,
        eqIndex: Int,
        masterGain: Double,
        freqs: List<Int>,
        gains: List<Double>,
        qs: List<Double>,
    ): ByteArray {
        val bandCount = min(10, min(freqs.size, min(gains.size, qs.size)))
        val stride = if (cmdId == RcspConstants.CUSTOM_CMD_EQ7) 7 else 6
        val out = ByteArray(5 + bandCount * stride)
        out[0] = (cmdId and 0xFF).toByte()
        out[1] = ((bandCount * stride + 3) and 0xFF).toByte()
        out[2] = (eqIndex and 0xFF).toByte()

        val mg = Math.round(masterGain * 100.0).toInt()
        out[3] = (mg and 0xFF).toByte()
        out[4] = ((mg ushr 8) and 0xFF).toByte()

        var pos = 5
        for (i in 0 until bandCount) {
            val f = freqs[i]
            val g = Math.round(gains[i] * 100.0).toInt()
            val q = Math.round(qs[i] * 100.0).toInt()
            out[pos++] = (f and 0xFF).toByte()
            out[pos++] = ((f ushr 8) and 0xFF).toByte()
            out[pos++] = (g and 0xFF).toByte()
            out[pos++] = ((g ushr 8) and 0xFF).toByte()
            out[pos++] = (q and 0xFF).toByte()
            out[pos++] = ((q ushr 8) and 0xFF).toByte()
            if (stride == 7) {
                out[pos++] = 2 // Peaking filter
            }
        }
        return out
    }

    fun parseEqCustomPayload(cmdId: Int, payload: ByteArray): RcspEqReadResult? {
        if (payload.size <= 9) return null
        val stride = if (cmdId == RcspConstants.CUSTOM_CMD_EQ7) 7 else 6
        val index = payload[0].toInt() and 0xFF
        val masterGain = toSigned16(payload[1].toInt(), payload[2].toInt()) / 100.0
        val freqs = mutableListOf<Int>()
        val gains = mutableListOf<Double>()
        val qs = mutableListOf<Double>()

        var i = 3
        while (i + stride <= payload.size) {
            val f = (payload[i].toInt() and 0xFF) or ((payload[i + 1].toInt() and 0xFF) shl 8)
            val g = toSigned16(payload[i + 2].toInt(), payload[i + 3].toInt()) / 100.0
            val q = toSigned16(payload[i + 4].toInt(), payload[i + 5].toInt()) / 100.0
            freqs.add(f)
            gains.add(g)
            qs.add(q)
            i += stride
        }
        if (freqs.isEmpty()) return null
        return RcspEqReadResult(cmdId, index, masterGain, freqs, gains, qs)
    }

    fun parseAdvInfo(data: ByteArray): RcspAdvInfo {
        val info = RcspAdvInfo()
        var i = 0
        while (i + 2 <= data.size) {
            val len = data[i].toInt() and 0xFF
            if (len <= 0 || i + 1 + len > data.size) break
            val type = data[i + 1].toInt() and 0xFF
            val valBytes = data.copyOfRange(i + 2, i + 1 + len)
            i += len + 1

            when (type) {
                0 -> {
                    if (valBytes.isNotEmpty()) {
                        val v0 = valBytes[0].toInt() and 0xFF
                        info.leftCharging = ((v0 ushr 7) and 1) == 1
                        info.leftBattery = v0 and 0x7F
                    }
                    if (valBytes.size >= 2) {
                        val v1 = valBytes[1].toInt() and 0xFF
                        info.rightCharging = ((v1 ushr 7) and 1) == 1
                        info.rightBattery = v1 and 0x7F
                    }
                    if (valBytes.size >= 3) {
                        val v2 = valBytes[2].toInt() and 0xFF
                        info.boxCharging = ((v2 ushr 7) and 1) == 1
                        info.boxBattery = v2 and 0x7F
                    }
                }
                1 -> {
                    info.deviceName = String(valBytes, StandardCharsets.UTF_8).replace("\u0000", "").trim()
                }
                2 -> {
                    var k = 0
                    while (k + 3 <= valBytes.size) {
                        val keyNum = valBytes[k].toInt() and 0xFF
                        val action = valBytes[k + 1].toInt() and 0xFF
                        val fnRaw = valBytes[k + 2].toInt() and 0xFF
                        val fn = if (fnRaw == 127) 0 else fnRaw
                        when (keyNum) {
                            1 -> {
                                val mapped = when (action) {
                                    1 -> 1; 2 -> 3; 3 -> 5; 4 -> 7; 5 -> 9
                                    else -> (keyNum shl 8) or action
                                }
                                info.keyMappings[mapped] = fn
                            }
                            2 -> {
                                val mapped = when (action) {
                                    1 -> 2; 2 -> 4; 3 -> 6; 4 -> 8; 5 -> 10
                                    else -> (keyNum shl 8) or action
                                }
                                info.keyMappings[mapped] = fn
                            }
                            else -> info.keyMappings[(keyNum shl 8) or action] = fn
                        }
                        k += 3
                    }
                }
                5 -> if (valBytes.isNotEmpty()) info.gamingMode = (valBytes[0].toInt() and 0xFF) == 2
                10 -> if (valBytes.isNotEmpty()) info.sleepMode = (valBytes[0].toInt() and 0xFF) == 1
                11 -> if (valBytes.isNotEmpty()) info.noiseMode = valBytes[0].toInt() and 0xFF
                12 -> if (valBytes.isNotEmpty()) info.volumeBalance = valBytes[0].toInt() and 0xFF
            }
        }
        return info
    }

    fun parseTargetInfo(data: ByteArray): RcspTargetInfo {
        var fw: String? = null
        var battery: Int? = null
        var name: String? = null
        var i = 0
        while (i + 2 <= data.size) {
            val len = data[i].toInt() and 0xFF
            if (len <= 0 || i + 1 + len > data.size) break
            val type = data[i + 1].toInt() and 0xFF
            val valBytes = data.copyOfRange(i + 2, i + 1 + len)
            i += len + 1
            when {
                type == 1 && valBytes.isNotEmpty() -> battery = valBytes[0].toInt() and 0xFF
                type == 5 && valBytes.size >= 2 -> {
                    val v = ((valBytes[0].toInt() and 0xFF) shl 8) or (valBytes[1].toInt() and 0xFF)
                    fw = "${(v ushr 12) and 0xF}.${(v ushr 8) and 0xF}.${(v ushr 4) and 0xF}.${v and 0xF}"
                }
                type == 16 && valBytes.isNotEmpty() -> {
                    name = String(valBytes, StandardCharsets.UTF_8).replace("\u0000", "").trim()
                }
            }
        }
        return RcspTargetInfo(fw, battery, name)
    }

    fun toHex(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }
}
