package com.example

import com.example.ble.protocol.CrcUtils
import com.example.ble.protocol.DalyBmsProtocol
import com.example.ble.protocol.JbdBmsProtocol
import com.example.ble.protocol.TdtBmsProtocol
import com.example.model.BmsTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BmsProtocolTest {

    @Test
    fun tdtCommandBuilderGeneratesValidModbusCrcFrame() {
        val cmd = TdtBmsProtocol.buildCommand(TdtBmsProtocol.HEAD_PRIMARY, TdtBmsProtocol.CMD_ANALOG)
        assertEquals(11, cmd.size)
        assertEquals(0x7E.toByte(), cmd[0])
        assertEquals(0x8C.toByte(), cmd[5])
        assertEquals(0x0D.toByte(), cmd[10])

        val expectedCrc = CrcUtils.crc16Modbus(cmd, 0, 8)
        val actualCrc = CrcUtils.readUInt16LE(cmd, 8)
        assertEquals(expectedCrc, actualCrc)
    }

    @Test
    fun tdtCurrentDecodingHandlesSignAndResolutionFlags() {
        // Charging +12.5A -> bit14=1 (0.1A), mag=125 -> 0x407D
        assertEquals(12.5, TdtBmsProtocol.decodeCurrent(0x4000 or 125), 0.001)
        // Discharging -34.2A -> bit15=1, bit14=1, mag=342 -> 0xC156
        assertEquals(-34.2, TdtBmsProtocol.decodeCurrent(0x8000 or 0x4000 or 342), 0.001)
        // Whole amp discharging -50A -> bit15=1, bit14=0, mag=50
        assertEquals(-50.0, TdtBmsProtocol.decodeCurrent(0x8000 or 50), 0.001)
        // Zero current
        assertEquals(0.0, TdtBmsProtocol.decodeCurrent(0x4000), 0.001)
    }

    @Test
    fun tdtAnalogAndWarningFramesAssembleAcrossMtuChunksAndParseAllFields() {
        // Construct a 4S LiFePO4 TDT 0x8C analog payload:
        // 4 cells: 3320, 3325, 3318, 3322 mV
        // 2 temps: 25.0°C (2980), 28.5°C (3015)
        // current: -15.4A (0xC000 | 154), packV: 13.28V (1328), remAh: 82.5Ah (825),
        // fullAh: 100.0Ah (1000), cycles: 42, designAh: 100.0Ah (1000), soc: 83%, soh: 99%
        val analogPayload = byteArrayOf(
            0x04, // 4 cells
            0x0C, 0xF8.toByte(), // 3320 mV
            0x0C, 0xFD.toByte(), // 3325 mV
            0x0C, 0xF6.toByte(), // 3318 mV
            0x0C, 0xFA.toByte(), // 3322 mV
            0x02, // 2 temp sensors
            0x0B, 0xA4.toByte(), // 2980 -> 25.0°C
            0x0B, 0xC7.toByte(), // 3015 -> 28.5°C
            0xC0.toByte(), 0x9A.toByte(), // -15.4A
            0x05, 0x30, // 13.28V
            0x03, 0x39, // 82.5Ah remaining
            0x03, 0xE8.toByte(), // 100.0Ah full
            0x00, 0x2A, // 42 cycles
            0x03, 0xE8.toByte(), // 100.0Ah design
            0x00, 0x53, // 83% SoC
            0x00, 0x63  // 99% SoH
        )
        val rawFrame = TdtBmsProtocol.buildCommand(TdtBmsProtocol.HEAD_PRIMARY, TdtBmsProtocol.CMD_ANALOG, analogPayload)

        val assembler = TdtBmsProtocol.FrameAssembler()
        val collected = mutableListOf<TdtBmsProtocol.ParsedFrame>()
        // Split into 20-byte BLE MTU chunks
        var idx = 0
        while (idx < rawFrame.size) {
            val end = (idx + 20).coerceAtMost(rawFrame.size)
            collected.addAll(assembler.append(rawFrame.copyOfRange(idx, end)))
            idx = end
        }

        assertEquals(1, collected.size)
        assertTrue(collected[0].crcValid)
        assertEquals(TdtBmsProtocol.CMD_ANALOG, collected[0].cmd)

        val telemetry = TdtBmsProtocol.parseAnalogPayload(collected[0].payload)
        assertEquals(4, telemetry.cellCount)
        assertEquals(3.320, telemetry.cellVoltages[0], 0.0001)
        assertEquals(3.325, telemetry.cellVoltages[1], 0.0001)
        assertEquals(7, telemetry.cellDeltaMv)
        assertEquals(2, telemetry.temperaturesC.size)
        assertEquals(25.0, telemetry.temperaturesC[0], 0.05)
        assertEquals(28.5, telemetry.temperaturesC[1], 0.05)
        assertEquals(-15.4, telemetry.current!!, 0.05)
        assertEquals(13.28, telemetry.packVoltage!!, 0.01)
        assertEquals(82.5, telemetry.remainingCapacityAh!!, 0.05)
        assertEquals(100.0, telemetry.designCapacityAh!!, 0.05)
        assertEquals(42, telemetry.cycles)
        assertEquals(83.0, telemetry.socPercent!!, 0.05)
        assertEquals(99.0, telemetry.sohPercent!!, 0.05)

        // Now parse a 0x8D warning frame for 4 cells, 2 temps:
        // status1=0x01 (Cell OV), status2=0x00, mosfet=0x06 (charge + discharge ON), bal=0x05 (cells 1 & 3)
        val warningPayload = byteArrayOf(
            0x04, // n=4 cells
            0x00, 0x00, 0x00, 0x00, // cell states
            0x02, // t=2 temps
            0x00, 0x00, // temp states
            0x00, // chg current state
            0x00, // total voltage state
            0x00, // dischg current state
            0x02, // operating mode = Discharging
            0x01, // status1 = Cell OV
            0x00, // status2 = 0
            0x06, // status3 = MOSFETs (0x02 | 0x04)
            0x00, 0x00, 0x00, 0x00, // status 4..7
            0x00, 0x01, // warning1..2 = Cell High Voltage Warning
            0x05 // balance bitmap -> bits 0 and 2 -> cells 1 and 3
        )
        val merged = TdtBmsProtocol.parseWarningPayload(warningPayload, telemetry)
        assertEquals(true, merged.chargeMosfetOn)
        assertEquals(true, merged.dischargeMosfetOn)
        assertEquals(setOf(1, 3), merged.balancingCells)
        assertTrue(merged.hasFault)
        assertTrue(merged.activeProtections.contains("Cell Overvoltage Protection"))
        assertEquals("Discharging", merged.operatingMode)
    }

    @Test
    fun jbdBasicInfoAndCellVoltageFramesParseCorrectly() {
        // Build JBD 0x03 payload: 13.42V, +10.25A, 95.00Ah rem, 100.00Ah nom, 12 cycles,
        // prodDate=2025-06-15 -> ((25 << 9) | (6 << 5) | 15) = 0x32CF,
        // balLow=0x0002 (cell 2), balHigh=0x0000, prot=0x0000, sw=0x23, soc=95%, fet=0x03, cells=4, ntc=2,
        // temps=24.0°C (2971 = 0x0B9B), 26.0°C (2991 = 0x0BAF)
        val payload = byteArrayOf(
            0x05, 0x3E, // 1342 -> 13.42V
            0x04, 0x01, // 1025 -> +10.25A
            0x25, 0x1C, // 9500 -> 95.00Ah
            0x27, 0x10, // 10000 -> 100.00Ah
            0x00, 0x0C, // 12 cycles
            0x32, 0xCF.toByte(), // 2025-06-15
            0x00, 0x02, // cell 2 balancing
            0x00, 0x00,
            0x00, 0x00, // no protections
            0x23, // v2.3
            0x5F, // 95%
            0x03, // charge + discharge MOS ON
            0x04, // 4 cells
            0x02, // 2 NTCs
            0x0B, 0x9B.toByte(), // 24.0°C
            0x0B, 0xAF.toByte()  // 26.0°C
        )
        val header = byteArrayOf(0xDD.toByte(), 0x03, 0x00, payload.size.toByte())
        val crcInput = byteArrayOf(0x00, payload.size.toByte()) + payload
        val crc = CrcUtils.jbdChecksum(crcInput)
        val raw = header + payload + byteArrayOf(((crc shr 8) and 0xFF).toByte(), (crc and 0xFF).toByte(), 0x77)

        val assembler = JbdBmsProtocol.FrameAssembler()
        val frames = assembler.append(raw)
        assertEquals(1, frames.size)
        assertTrue(frames[0].checksumValid)

        val t = JbdBmsProtocol.parseBasicInfo(frames[0].payload)
        assertEquals(13.42, t.packVoltage!!, 0.005)
        assertEquals(10.25, t.current!!, 0.005)
        assertEquals(95.0, t.socPercent!!, 0.1)
        assertEquals("2025-06-15", t.productionDate)
        assertEquals("v2.3", t.softwareVersion)
        assertEquals(setOf(2), t.balancingCells)
        assertFalse(t.hasFault)
        assertEquals(24.0, t.temperaturesC[0], 0.1)

        // Cell voltage frame (0x04)
        val cellsPayload = byteArrayOf(0x0D, 0x1B, 0x0D, 0x1D, 0x0D, 0x1A, 0x0D, 0x1C) // 3355, 3357, 3354, 3356 mV
        val withCells = JbdBmsProtocol.parseCellVoltages(cellsPayload, t)
        assertEquals(4, withCells.cellVoltages.size)
        assertEquals(3, withCells.cellDeltaMv)
    }

    @Test
    fun dalySocFrameAssemblesAndDecodesCorrectly() {
        // Daly 0x90 response: voltage=13.3V (133 = 0x0085), gather=0, current=-5.0A (29950 = 0x74FE), soc=78.5% (785 = 0x0311)
        val frame = ByteArray(13)
        frame[0] = 0xA5.toByte()
        frame[1] = 0x01
        frame[2] = DalyBmsProtocol.CMD_SOC
        frame[3] = 0x08
        frame[4] = 0x00; frame[5] = 0x85.toByte()
        frame[6] = 0x00; frame[7] = 0x00
        frame[8] = 0x74; frame[9] = 0xFE.toByte()
        frame[10] = 0x03; frame[11] = 0x11
        frame[12] = CrcUtils.dalyChecksum(frame, 0, 12).toByte()

        val assembler = DalyBmsProtocol.FrameAssembler()
        val parsed = assembler.append(frame)
        assertEquals(1, parsed.size)
        assertTrue(parsed[0].checksumValid)

        val telemetry = DalyBmsProtocol.parseFrame(parsed[0], BmsTelemetry(), mutableMapOf(), mutableMapOf())
        assertNotNull(telemetry.packVoltage)
        assertEquals(13.3, telemetry.packVoltage!!, 0.05)
        assertEquals(-5.0, telemetry.current!!, 0.05)
        assertEquals(78.5, telemetry.socPercent!!, 0.05)
    }
}
