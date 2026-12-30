package dev.spigenaudio.companion

import dev.spigenaudio.companion.protocol.QcyA001Codec
import dev.spigenaudio.companion.protocol.RcspCodec
import dev.spigenaudio.companion.protocol.RcspConstants
import dev.spigenaudio.companion.protocol.RcspFramer
import dev.spigenaudio.companion.protocol.SpigenModelId
import dev.spigenaudio.companion.protocol.SupportedModels
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ProtocolAndFilterTest {

    @Test
    fun `rcsp framer reassembles split notification chunks`() {
        val payload = RcspCodec.buildAncSceneCustomParam(mode = 1, scene = 5, level = 0)
        val frame = RcspCodec.packResponse(opCode = RcspConstants.OP_CUSTOM, sn = 42, status = 0, paramData = payload)

        val framer = RcspFramer()
        val firstHalf = frame.copyOfRange(0, 6)
        val secondHalf = frame.copyOfRange(6, frame.size)

        assertTrue(framer.feed(firstHalf).isEmpty())
        val parsed = framer.feed(secondHalf)
        assertEquals(1, parsed.size)
        assertEquals(RcspConstants.OP_CUSTOM, parsed[0].opCode)
        assertEquals(42, parsed[0].opCodeSn)
        assertEquals(payload.toList(), parsed[0].data.toList())

        val cmdFrame = RcspCodec.packCommand(opCode = RcspConstants.OP_CUSTOM, sn = 7, paramData = payload)
        val cmdParsed = framer.feed(cmdFrame)
        assertEquals(1, cmdParsed.size)
        assertTrue(cmdParsed[0].isCommand)
        assertEquals(7, cmdParsed[0].opCodeSn)
        assertEquals(payload.toList(), cmdParsed[0].data.toList())
    }

    @Test
    fun `rcsp eq parametric cmd34 round trip preserves bands and index`() {
        val freqs = SupportedModels.SA_HP_P10_FREQS
        val gains = listOf(4.5, -2.0, 1.0, 0.0, 2.5, 3.0, -1.5, 4.0, 2.0, 1.0)
        val qs = SupportedModels.SA_HP_P10_QS
        val safeMaster = RcspCodec.computeSafeMasterGain(freqs, gains, qs)

        val wire = RcspCodec.buildEqParametricPayload(
            cmdId = RcspConstants.CUSTOM_CMD_EQ7,
            eqIndex = 255,
            masterGain = safeMaster,
            freqs = freqs,
            gains = gains,
            qs = qs,
        )
        assertEquals(RcspConstants.CUSTOM_CMD_EQ7, wire[0].toInt() and 0xFF)
        val body = wire.copyOfRange(2, wire.size)
        val decoded = RcspCodec.parseEqCustomPayload(RcspConstants.CUSTOM_CMD_EQ7, body)
        assertNotNull(decoded)
        assertEquals(255, decoded!!.index)
        assertEquals(10, decoded.freqs.size)
        assertEquals(freqs, decoded.freqs)
        for (i in gains.indices) {
            assertEquals(gains[i], decoded.gains[i], 0.02)
        }
    }

    @Test
    fun `anti clipping master gain attenuates heavy bass boost`() {
        val boostGains = List(10) { 8.0 }
        val master = RcspCodec.computeSafeMasterGain(
            freqs = SupportedModels.SA_HP_P10_FREQS,
            gains = boostGains,
            qs = SupportedModels.SA_HP_P10_QS,
        )
        assertTrue(master < 0.0, "Expected negative attenuation, got $master")
    }

    @Test
    fun `qcy a001 eq and battery codecs round trip`() {
        val gains = listOf(5.0, 3.0, -2.0, 0.0, 1.0, 4.0, -1.0, 2.0, 6.0, -3.0)
        val eqBytes = QcyA001Codec.buildEqWrite(eqType = 255, gains = gains)
        val parsedEq = QcyA001Codec.parseEqRead(eqBytes)
        assertNotNull(parsedEq)
        assertEquals(255, parsedEq!!.eqType)
        assertEquals(gains, parsedEq.gains)

        val bat = QcyA001Codec.parseBattery(byteArrayOf(0xD5.toByte(), 0x50, 0x64))
        assertNotNull(bat)
        assertEquals(85, bat!!.left)
        assertTrue(bat.leftCharging)
        assertEquals(80, bat.right)
        assertEquals(100, bat.box)
    }

    @Test
    fun `only official Spigen models pass device filter`() {
        assertEquals(
            SpigenModelId.SA_HP_P10,
            SupportedModels.matchSupportedSpec(vendorId = SupportedModels.VENDOR_SA_HP_P10)?.modelId,
        )
        assertEquals(
            SpigenModelId.SA_TW_S10,
            SupportedModels.matchSupportedSpec(deviceName = "Spigen SA-TW S10")?.modelId,
        )
        assertEquals(
            SpigenModelId.SA_TW_P20,
            SupportedModels.matchSupportedSpec(vendorId = SupportedModels.VENDOR_SA_TW_P20)?.modelId,
        )
        assertEquals(
            SpigenModelId.SA_TW_P10,
            SupportedModels.matchSupportedSpec(vendorId = SupportedModels.VENDOR_SA_TW_P10)?.modelId,
        )

        assertNull(SupportedModels.matchSupportedSpec(deviceName = "Sony WH-1000XM5"))
        assertNull(SupportedModels.matchSupportedSpec(deviceName = "AirPods Pro"))
        assertNull(SupportedModels.matchSupportedSpec(vendorId = 99999, deviceName = "Generic Headset"))
    }

    @Test
    fun `anc sub-scene support matches each Spigen model`() {
        assertEquals(5, SupportedModels.SPEC_SA_HP_P10.supportedAncScenes.size)
        assertEquals(4, SupportedModels.SPEC_SA_TW_P10.supportedAncScenes.size)
        assertEquals(3, SupportedModels.SPEC_SA_TW_P20.supportedAncScenes.size)
        assertEquals(0, SupportedModels.SPEC_SA_TW_S10.supportedAncScenes.size)
    }
}
