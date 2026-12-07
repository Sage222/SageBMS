package com.example

import com.example.ble.protocol.CrcUtils
import com.example.ble.protocol.DalyBmsProtocol
import com.example.ble.protocol.HumsienkBmcProtocol
import com.example.ble.protocol.JbdBmsProtocol
import com.example.ble.protocol.ReadOnlyCommandGuard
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

    @Test
    fun humsienkBmcFramesAssembleAcrossMtuChunksAndParseAllFields() {
        fun wrapBmc(cmd: Byte, payload: ByteArray): ByteArray {
            val out = ByteArray(3 + payload.size + 2)
            out[0] = HumsienkBmcProtocol.HEAD
            out[1] = cmd
            out[2] = payload.size.toByte()
            payload.copyInto(out, 3)
            var sum = (cmd.toInt() and 0xFF) + (payload.size and 0xFF)
            for (b in payload) sum += (b.toInt() and 0xFF)
            out[3 + payload.size] = (sum and 0xFF).toByte()
            out[4 + payload.size] = ((sum shr 8) and 0xFF).toByte()
            return out
        }

        // 0x21 Pack Info: 13.34V (0x0536), -12.5A (-125 = 0xFF83), 84% SoC, 99% SoH, 84.0Ah rem, 100.0Ah full, 19 cycles, 2 temps (24.5°C = 2975, 26.0°C = 2990)
        val packPayload = byteArrayOf(
            0x05, 0x36,
            0xFF.toByte(), 0x83.toByte(),
            84,
            99,
            0x03, 0x48, // 840 -> 84.0Ah
            0x03, 0xE8.toByte(), // 1000 -> 100.0Ah
            0x00, 0x13, // 19 cycles
            0x0B, 0x9F.toByte(), // 2975 -> 24.5°C
            0x0B, 0xAE.toByte()  // 2990 -> 26.0°C
        )
        val packFrame = wrapBmc(HumsienkBmcProtocol.CMD_PACK_INFO, packPayload)

        val assembler = HumsienkBmcProtocol.FrameAssembler()
        val parsedPack = mutableListOf<HumsienkBmcProtocol.ParsedFrame>()
        parsedPack.addAll(assembler.append(packFrame.copyOfRange(0, 10)))
        parsedPack.addAll(assembler.append(packFrame.copyOfRange(10, packFrame.size)))
        assertEquals(1, parsedPack.size)
        assertTrue(parsedPack[0].checksumValid)

        var telemetry = HumsienkBmcProtocol.parsePackInfoPayload(parsedPack[0].payload)
        assertEquals(13.34, telemetry.packVoltage!!, 0.01)
        assertEquals(-12.5, telemetry.current!!, 0.05)
        assertEquals(84.0, telemetry.socPercent!!, 0.1)
        assertEquals(99.0, telemetry.sohPercent!!, 0.1)
        assertEquals(84.0, telemetry.remainingCapacityAh!!, 0.1)
        assertEquals(100.0, telemetry.fullCapacityAh!!, 0.1)
        assertEquals(19, telemetry.cycles)
        assertEquals(2, telemetry.temperaturesC.size)
        assertEquals(24.5, telemetry.temperaturesC[0], 0.1)

        // 0x22 Cell Voltages: 3334, 3336, 3332, 3338 mV
        val cellPayload = byteArrayOf(0x0D, 0x06, 0x0D, 0x08, 0x0D, 0x04, 0x0D, 0x0A)
        val cellFrame = wrapBmc(HumsienkBmcProtocol.CMD_CELL_VOLTAGES, cellPayload)
        val parsedCells = assembler.append(cellFrame)
        assertEquals(1, parsedCells.size)
        assertTrue(parsedCells[0].checksumValid)
        telemetry = HumsienkBmcProtocol.parseCellVoltagesPayload(parsedCells[0].payload, telemetry)
        assertEquals(4, telemetry.cellCount)
        assertEquals(6, telemetry.cellDeltaMv)

        // 0x20 Status: MOS=0x0003 (CHG+DSG ON), heater=0x01, err=0x0000000000, bal=0x000009 (cells 1 & 4)
        val statusPayload = byteArrayOf(
            0x03, 0x00,
            0x01,
            0x00, 0x00, 0x00, 0x00, 0x00,
            0x09, 0x00, 0x00
        )
        val statusFrame = wrapBmc(HumsienkBmcProtocol.CMD_STATUS, statusPayload)
        val parsedStatus = assembler.append(statusFrame)
        assertEquals(1, parsedStatus.size)
        assertTrue(parsedStatus[0].checksumValid)
        telemetry = HumsienkBmcProtocol.parseStatusPayload(parsedStatus[0].payload, telemetry)
        assertEquals(true, telemetry.chargeMosfetOn)
        assertEquals(true, telemetry.dischargeMosfetOn)
        assertEquals(true, telemetry.heaterOn)
        assertEquals(setOf(1, 4), telemetry.balancingCells)
        assertFalse(telemetry.hasFault)
    }

    @Test
    fun readOnlyCommandGuardAllowsTelemetryQueriesAndBlocksAllWrites() {
        // Allowed TDT read-only queries
        for (head in TdtBmsProtocol.CMD_HEADS) {
            assertTrue(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(TdtBmsProtocol.buildCommand(head, TdtBmsProtocol.CMD_ANALOG)))
            assertTrue(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(TdtBmsProtocol.buildCommand(head, TdtBmsProtocol.CMD_WARNING)))
            assertTrue(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(TdtBmsProtocol.buildCommand(head, TdtBmsProtocol.CMD_VERSION)))
            assertTrue(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(TdtBmsProtocol.buildCommand(head, TdtBmsProtocol.CMD_MODEL)))
        }

        // Allowed JBD read-only queries
        assertTrue(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(JbdBmsProtocol.REQ_BASIC_INFO))
        assertTrue(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(JbdBmsProtocol.REQ_CELL_VOLTAGES))
        assertTrue(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(JbdBmsProtocol.REQ_DEVICE_NAME))

        // Allowed Daly read-only queries
        for (cmd in listOf(
            DalyBmsProtocol.CMD_SOC,
            DalyBmsProtocol.CMD_MOS_STATUS,
            DalyBmsProtocol.CMD_STATUS_INFO,
            DalyBmsProtocol.CMD_CELL_VOLTAGES,
            DalyBmsProtocol.CMD_TEMPERATURES,
            DalyBmsProtocol.CMD_CELL_BALANCE,
            DalyBmsProtocol.CMD_FAILURE_CODES
        )) {
            assertTrue(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(DalyBmsProtocol.buildCommand(cmd)))
        }

        // Allowed HumsiENK BMC read-only queries
        assertTrue(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(HumsienkBmcProtocol.REQ_STATUS))
        assertTrue(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(HumsienkBmcProtocol.REQ_PACK_INFO))
        assertTrue(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(HumsienkBmcProtocol.REQ_CELL_VOLTAGES))

        // BLOCKED: JBD MOSFET toggle / write command (0x5A)
        val jbdMosfetWrite = byteArrayOf(0xDD.toByte(), 0x5A, 0xE1.toByte(), 0x02, 0x00, 0x03, 0xFF.toByte(), 0x1A, 0x77)
        assertFalse(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(jbdMosfetWrite))

        // BLOCKED: JBD factory mode enter
        val jbdFactoryMode = byteArrayOf(0xDD.toByte(), 0x5A, 0x00, 0x02, 0x56, 0x78, 0xFF.toByte(), 0x30, 0x77)
        assertFalse(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(jbdFactoryMode))

        // BLOCKED: Daly discharge MOSFET toggle (0xD9) & charge MOSFET toggle (0xDA)
        val dalyMosfetWrite = byteArrayOf(0xA5.toByte(), 0x40, 0xD9.toByte(), 0x08, 0x01, 0, 0, 0, 0, 0, 0, 0, 0xC7.toByte())
        assertFalse(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(dalyMosfetWrite))

        // BLOCKED: TDT write/control frame with payload
        val tdtWithPayload = TdtBmsProtocol.buildCommand(TdtBmsProtocol.HEAD_PRIMARY, TdtBmsProtocol.CMD_ANALOG, byteArrayOf(0x01))
        assertFalse(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(tdtWithPayload))

        // BLOCKED: TDT unknown opcode
        val tdtUnknownOp = TdtBmsProtocol.buildCommand(TdtBmsProtocol.HEAD_PRIMARY, 0x99.toByte())
        assertFalse(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(tdtUnknownOp))

        // BLOCKED: HumsiENK BMC non-read opcode & non-zero payload length
        assertFalse(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(byteArrayOf(0xAA.toByte(), 0x30, 0x00, 0x30, 0x00)))
        assertFalse(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(byteArrayOf(0xAA.toByte(), 0x21, 0x01, 0x01, 0x23, 0x00)))
        assertFalse(ReadOnlyCommandGuard.isAllowedReadOnlyQuery(ByteArray(0)))
    }

    @Test
    fun tdtLittleEndianAnalogFrameWithLeLengthDecodesAccurately() {
        // Real patman15/aiobmsble tdt_bms.py Little-Endian 0x8C analog payload for a 4S 12V 100Ah HumsiENK pack:
        // 4 cells LE: 3330 (02 0D), 3332 (04 0D), 3329 (01 0D), 3331 (03 0D) -> sum = 13.322V
        // 2 temps LE: 25.0°C (2980 = A4 0B), 27.5°C (3005 = BD 0B)
        // current LE: -12.4A (0xC07C -> 7C C0), packV LE: 13.32V (1332 = 34 05),
        // remAh LE: 88.5Ah (885 = 75 03), fullAh LE: 100.0Ah (1000 = E8 03),
        // cycles LE: 7 (07 00), designAh LE: 100.0Ah (1000 = E8 03),
        // soc LE: 89% (59 00), soh LE: 100% (64 00)
        val payload = byteArrayOf(
            0x04,
            0x02, 0x0D,
            0x04, 0x0D,
            0x01, 0x0D,
            0x03, 0x0D,
            0x02,
            0xA4.toByte(), 0x0B,
            0xBD.toByte(), 0x0B,
            0x7C, 0xC0.toByte(),
            0x34, 0x05,
            0x75, 0x03,
            0xE8.toByte(), 0x03,
            0x07, 0x00,
            0xE8.toByte(), 0x03,
            0x59, 0x00,
            0x64, 0x00
        )

        // Wrap with 8-byte header where bytes[6..7] payload length is ALSO Little-Endian
        val body = ByteArray(8 + payload.size)
        body[0] = TdtBmsProtocol.HEAD_PRIMARY
        body[1] = 0x00
        body[2] = 0x01
        body[3] = 0x03
        body[4] = 0x00
        body[5] = TdtBmsProtocol.CMD_ANALOG
        body[6] = (payload.size and 0xFF).toByte()
        body[7] = ((payload.size shr 8) and 0xFF).toByte()
        payload.copyInto(body, 8)
        val crc = CrcUtils.crc16Modbus(body)
        val rawFrame = body + byteArrayOf((crc and 0xFF).toByte(), ((crc shr 8) and 0xFF).toByte(), TdtBmsProtocol.TAIL)

        val assembler = TdtBmsProtocol.FrameAssembler()
        val frames = assembler.append(rawFrame.copyOfRange(0, 20)) + assembler.append(rawFrame.copyOfRange(20, rawFrame.size))
        assertEquals(1, frames.size)
        assertTrue(frames[0].crcValid)

        val telemetry = TdtBmsProtocol.parseAnalogPayload(frames[0].payload)
        assertEquals(4, telemetry.cellCount)
        assertEquals(3.330, telemetry.cellVoltages[0], 0.001)
        assertEquals(3.332, telemetry.cellVoltages[1], 0.001)
        assertEquals(3.329, telemetry.cellVoltages[2], 0.001)
        assertEquals(3.331, telemetry.cellVoltages[3], 0.001)
        assertEquals(13.32, telemetry.packVoltage!!, 0.01)
        assertEquals(-12.4, telemetry.current!!, 0.05)
        assertEquals(88.5, telemetry.remainingCapacityAh!!, 0.1)
        assertEquals(100.0, telemetry.fullCapacityAh!!, 0.1)
        assertEquals(7, telemetry.cycles)
        assertEquals(89.0, telemetry.socPercent!!, 0.1)
        assertEquals(100.0, telemetry.sohPercent!!, 0.1)
        assertEquals(25.0, telemetry.temperaturesC[0], 0.1)
        assertEquals(27.5, telemetry.temperaturesC[1], 0.1)
    }

    @Test
    fun tdtOneByteTemperatureAndLeadingPackIdVariantDecodesAccurately() {
        // Variant with leading pack-ID byte (0x01) + 4 LE cells + 3 single-byte temps (raw - 50)
        val payload = byteArrayOf(
            0x01, // leading pack ID
            0x04, // 4 cells
            0xFA.toByte(), 0x0C, // 3322 mV
            0xFB.toByte(), 0x0C, // 3323 mV
            0xF9.toByte(), 0x0C, // 3321 mV
            0xFC.toByte(), 0x0C, // 3324 mV
            0x03, // 3 single-byte temp sensors
            74, // 24°C (74 - 50)
            75, // 25°C (75 - 50)
            78, // 28°C (78 - 50)
            0x00, 0x40, // 0.0A
            0x31, 0x05, // 13.29V
            0xBC.toByte(), 0x02, // 70.0Ah
            0xE8.toByte(), 0x03, // 100.0Ah
            0x05, 0x00, // 5 cycles
            0xE8.toByte(), 0x03, // 100.0Ah
            0x46, 0x00, // 70% SoC
            0x64, 0x00  // 100% SoH
        )

        val telemetry = TdtBmsProtocol.parseAnalogPayload(payload)
        assertEquals(4, telemetry.cellCount)
        assertEquals(13.29, telemetry.packVoltage!!, 0.01)
        assertEquals(0.0, telemetry.current!!, 0.01)
        assertEquals(70.0, telemetry.socPercent!!, 0.1)
        assertEquals(3, telemetry.temperaturesC.size)
        assertEquals(24.0, telemetry.temperaturesC[0], 0.1)
        assertEquals(28.0, telemetry.temperaturesC[2], 0.1)
    }

    @Test
    fun humsienkBmcLittleEndianAt13Point00VoltsDoesNotFlipToBigEndian() {
        // 13.00V = 1300 = 0x0514 -> LE bytes [0x14, 0x05] whose BE reading would be 0x1405 = 51.25V (also in 8..75V!)
        val packPayloadLe = byteArrayOf(
            0x14, 0x05, // 13.00V LE
            0xCE.toByte(), 0xFF.toByte(), // -50 -> -5.0A LE
            72, // 72% SoC
            100, // 100% SoH
            0xD0.toByte(), 0x02, // 720 -> 72.0Ah LE
            0xE8.toByte(), 0x03, // 1000 -> 100.0Ah LE
            0x04, 0x00, // 4 cycles LE
            0xA4.toByte(), 0x0B // 2980 -> 25.0°C LE
        )
        val t = HumsienkBmcProtocol.parsePackInfoPayload(packPayloadLe)
        assertEquals(13.00, t.packVoltage!!, 0.01)
        assertEquals(-5.0, t.current!!, 0.05)
        assertEquals(72.0, t.remainingCapacityAh!!, 0.1)
        assertEquals(100.0, t.fullCapacityAh!!, 0.1)
        assertEquals(4, t.cycles)
        assertEquals(25.0, t.temperaturesC[0], 0.1)
    }
}

