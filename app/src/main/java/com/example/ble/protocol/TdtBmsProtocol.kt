package com.example.ble.protocol

import com.example.ble.protocol.CrcUtils.crc16Modbus
import com.example.ble.protocol.CrcUtils.readUInt16BE
import com.example.ble.protocol.CrcUtils.readUInt16LE
import com.example.ble.protocol.CrcUtils.readUInt32BE
import com.example.model.BmsProtocolType
import com.example.model.BmsTelemetry
import kotlin.math.ceil

/**
 * TDT BMS binary protocol implementation based on patman15/aiobmsble (tdt_bms.py),
 * used by HumsiENK Smart LiFePO4 batteries (HS*, HS30A3, etc.) and WattCycle/TDT packs.
 */
object TdtBmsProtocol {

    const val HEAD_PRIMARY: Byte = 0x7E
    const val HEAD_ALTERNATE: Byte = 0x1E
    const val TAIL: Byte = 0x0D

    val CMD_HEADS: List<Byte> = listOf(HEAD_PRIMARY, HEAD_ALTERNATE)

    const val CMD_ANALOG: Byte = 0x8C.toByte()
    const val CMD_WARNING: Byte = 0x8D.toByte()
    const val CMD_PARAMS: Byte = 0x8E.toByte()
    const val CMD_VERSION: Byte = 0x92.toByte()
    const val CMD_MODEL: Byte = 0x93.toByte()

    private const val MIN_FRAME_LEN = 11

    /**
     * Constructs a TDT request frame matching patman15/aiobmsble tdt_bms.py `_cmd()`:
     * [head, 0x00, 0x01, 0x03, 0x00, cmd, lenH, lenL, ...data, crcLo, crcHi, 0x0D]
     */
    fun buildCommand(head: Byte, cmd: Byte, data: ByteArray = ByteArray(0)): ByteArray {
        val body = ByteArray(8 + data.size)
        body[0] = head
        body[1] = 0x00
        body[2] = 0x01
        body[3] = 0x03
        body[4] = 0x00
        body[5] = cmd
        body[6] = ((data.size shr 8) and 0xFF).toByte()
        body[7] = (data.size and 0xFF).toByte()
        if (data.isNotEmpty()) {
            System.arraycopy(data, 0, body, 8, data.size)
        }
        val crc = crc16Modbus(body)
        val frame = ByteArray(body.size + 3)
        System.arraycopy(body, 0, frame, 0, body.size)
        frame[body.size] = (crc and 0xFF).toByte()
        frame[body.size + 1] = ((crc shr 8) and 0xFF).toByte()
        frame[body.size + 2] = TAIL
        return frame
    }

    data class ParsedFrame(
        val head: Byte,
        val cmd: Byte,
        val payload: ByteArray,
        val crcValid: Boolean,
        val rawFrame: ByteArray
    )

    /**
     * Stateful BLE notification chunk assembler for TDT binary frames.
     * Supports standard 8-byte header ([head, ver, sub, ctrl, unused, cmd, lenH, lenL])
     * as well as 7-byte compact variants and TDT firmware CRC quirks.
     */
    class FrameAssembler {
        private val buffer = ArrayList<Byte>(256)

        fun reset() {
            buffer.clear()
        }

        fun append(chunk: ByteArray): List<ParsedFrame> {
            val frames = mutableListOf<ParsedFrame>()
            for (b in chunk) {
                if (buffer.isEmpty()) {
                    if (b == HEAD_PRIMARY || b == HEAD_ALTERNATE) {
                        buffer.add(b)
                    }
                } else {
                    buffer.add(b)
                }

                tryExtractFrame()?.let { extracted ->
                    frames.add(extracted)
                }

                if (buffer.size > 512) {
                    buffer.clear()
                }
            }
            return frames
        }

        private fun tryExtractFrame(): ParsedFrame? {
            if (buffer.size < MIN_FRAME_LEN) return null
            val bytes = buffer.toByteArray()

            // Primary TDT header layout (8-byte header):
            // [0]=head, [1]=ver, [2]=sub, [3]=ctrl, [4]=unused, [5]=cmd, [6..7]=payloadLen
            val payloadLenBE = readUInt16BE(bytes, 6)
            val expectedLen8 = 8 + payloadLenBE + 3

            if (payloadLenBE in 1..400 && bytes.size == expectedLen8 && bytes.last() == TAIL) {
                val frame = buildParsedFrame(bytes, cmdIndex = 5, payloadStart = 8)
                buffer.clear()
                return frame
            }

            // Secondary compact layout (7-byte header: [0]=head, [1]=ver, [2..3]=cmd, [4..5]=lenLE, [6]=addr)
            val payloadLenLE = readUInt16LE(bytes, 4)
            val expectedLen7 = 7 + payloadLenLE + 3
            if (payloadLenLE in 1..400 && bytes.size == expectedLen7 && bytes.last() == TAIL &&
                (bytes[3] == CMD_ANALOG || bytes[3] == CMD_WARNING || bytes[3] == CMD_VERSION || bytes[3] == CMD_MODEL)
            ) {
                val frame = buildParsedFrame(bytes, cmdIndex = 3, payloadStart = 7)
                buffer.clear()
                return frame
            }

            // Fallback: if buffer ends with TAIL and matches valid Modbus CRC over bytes[0..len-4]
            if (bytes.last() == TAIL && bytes.size >= MIN_FRAME_LEN) {
                val computed = crc16Modbus(bytes, 0, bytes.size - 3)
                val rxLe = readUInt16LE(bytes, bytes.size - 3)
                val rxBe = readUInt16BE(bytes, bytes.size - 3)
                if (computed == rxLe || computed == rxBe) {
                    val cmdByte = bytes[5]
                    val frame = ParsedFrame(
                        head = bytes[0],
                        cmd = cmdByte,
                        payload = bytes.copyOfRange(8, bytes.size - 3),
                        crcValid = true,
                        rawFrame = bytes
                    )
                    buffer.clear()
                    return frame
                }
            }

            return null
        }

        private fun buildParsedFrame(bytes: ByteArray, cmdIndex: Int, payloadStart: Int): ParsedFrame {
            val computed = crc16Modbus(bytes, 0, bytes.size - 3)
            val rxLe = readUInt16LE(bytes, bytes.size - 3)
            val rxBe = readUInt16BE(bytes, bytes.size - 3)
            val crcValid = (computed == rxLe) || (computed == rxBe)
            val payload = if (payloadStart < bytes.size - 3) {
                bytes.copyOfRange(payloadStart, bytes.size - 3)
            } else {
                ByteArray(0)
            }
            return ParsedFrame(
                head = bytes[0],
                cmd = bytes[cmdIndex],
                payload = payload,
                crcValid = crcValid,
                rawFrame = bytes
            )
        }
    }

    /**
     * Decodes TDT current register (patman15/aiobmsble tdt_bms.py):
     * - Bit 15 (0x8000): Sign (1 = discharging/negative, 0 = charging/positive)
     * - Bit 14 (0x4000): Resolution (1 = 0.1A steps, 0 = 1A steps)
     * - Bits 0..13 (0x3FFF): Unsigned magnitude
     */
    fun decodeCurrent(rawUInt16: Int): Double {
        val isNegative = (rawUInt16 and 0x8000) != 0
        val isTenthAmp = (rawUInt16 and 0x4000) != 0
        val magnitude = rawUInt16 and 0x3FFF
        val amps = if (isTenthAmp) magnitude / 10.0 else magnitude.toDouble()
        return if (isNegative) -amps else amps
    }

    /**
     * Decodes TDT temperature register: (raw - 2730) / 10.0 °C.
     */
    fun decodeTemperature(rawUInt16: Int): Double? {
        if (rawUInt16 == 0 || rawUInt16 == 0xFFFF) return null
        val kelvinC = (rawUInt16 - 2730) / 10.0
        if (kelvinC in -50.0..150.0) return kelvinC
        val offsetC = rawUInt16 - 50.0
        return if (offsetC in -50.0..150.0) offsetC else null
    }

    /**
     * Parses TDT 0x8C analog telemetry frame payload and merges into [base].
     */
    fun parseAnalogPayload(payload: ByteArray, base: BmsTelemetry = BmsTelemetry()): BmsTelemetry {
        if (payload.size < 16) return base

        val cellCount = payload[0].toInt() and 0xFF
        if (cellCount !in 1..32) return base

        val tempCountPos = 1 + cellCount * 2
        if (tempCountPos >= payload.size) return base

        val cells = ArrayList<Double>(cellCount)
        for (i in 0 until cellCount) {
            val mv = readUInt16BE(payload, 1 + i * 2)
            cells.add(mv / 1000.0)
        }

        val tempCount = payload[tempCountPos].toInt() and 0xFF
        val tempsStart = tempCountPos + 1
        val summaryStart = tempsStart + tempCount * 2
        if (tempCount > 16 || summaryStart + 14 > payload.size) return base

        val temps = mutableListOf<Double>()
        val tempLabels = mutableListOf<String>()
        for (i in 0 until tempCount) {
            val rawTemp = readUInt16BE(payload, tempsStart + i * 2)
            val decoded = decodeTemperature(rawTemp)
            if (decoded != null) {
                temps.add(decoded)
                tempLabels.add(
                    when {
                        tempCount >= 2 && i == tempCount - 1 -> "MOSFET"
                        tempCount >= 3 && i == tempCount - 2 -> "Ambient / PCB"
                        else -> "Cell Temp ${i + 1}"
                    }
                )
            }
        }

        val currentRaw = readUInt16BE(payload, summaryStart)
        val current = decodeCurrent(currentRaw)
        val voltage = readUInt16BE(payload, summaryStart + 2) / 100.0
        val remCapRaw = readUInt16BE(payload, summaryStart + 4)
        val fullCapRaw = readUInt16BE(payload, summaryStart + 6)
        val cycles = readUInt16BE(payload, summaryStart + 8)
        val designCapRaw = readUInt16BE(payload, summaryStart + 10)
        val socRaw = readUInt16BE(payload, summaryStart + 12)
        val sohRaw = if (summaryStart + 16 <= payload.size) {
            readUInt16BE(payload, summaryStart + 14)
        } else null

        val designCapacityAh = if (designCapRaw > 0) designCapRaw / 10.0 else base.designCapacityAh
        val remainingCapacityAh = remCapRaw / 10.0
        val fullCapacityAh = when {
            fullCapRaw > 0 && fullCapRaw != 0xFFFF -> fullCapRaw / 10.0
            else -> designCapacityAh
        }
        val socPercent = if (socRaw > 100) (socRaw / 10.0).coerceIn(0.0, 100.0) else socRaw.toDouble().coerceIn(0.0, 100.0)
        val sohPercent = sohRaw?.takeIf { it > 0 }?.let {
            if (it > 100) (it / 10.0).coerceIn(0.0, 100.0) else it.toDouble().coerceIn(0.0, 100.0)
        } ?: base.sohPercent

        // Optional extended fields in longer 0x8C frames
        var accumulatedAh = base.accumulatedCapacityAh
        var remainingMin = base.remainingTimeMinutes
        var sleepMin = base.sleepTimeMinutes
        val extPos = summaryStart + 16
        if (extPos + 4 <= payload.size) {
            val accRaw = readUInt32BE(payload, extPos)
            if (accRaw in 1L..100_000_000L) accumulatedAh = accRaw / 10.0
        }
        if (extPos + 8 <= payload.size) {
            val remTimeRaw = readUInt32BE(payload, extPos + 4)
            if (remTimeRaw in 1L..525_600L) remainingMin = remTimeRaw.toInt()
        }
        if (extPos + 10 <= payload.size) {
            val sleepRaw = readUInt16BE(payload, extPos + 8)
            if (sleepRaw in 1..65534) sleepMin = sleepRaw
        }

        return base.copy(
            timestampMs = System.currentTimeMillis(),
            protocolUsed = BmsProtocolType.TDT,
            packVoltage = voltage,
            current = current,
            socPercent = socPercent,
            sohPercent = sohPercent,
            remainingCapacityAh = remainingCapacityAh,
            fullCapacityAh = fullCapacityAh,
            designCapacityAh = designCapacityAh,
            accumulatedCapacityAh = accumulatedAh,
            cycles = cycles,
            cellCount = cellCount,
            cellVoltages = cells,
            temperaturesC = temps,
            temperatureLabels = tempLabels,
            remainingTimeMinutes = remainingMin,
            sleepTimeMinutes = sleepMin
        )
    }

    /**
     * Parses TDT 0x8D warning/status/MOSFET/balancing frame payload and merges into [base].
     */
    fun parseWarningPayload(payload: ByteArray, base: BmsTelemetry = BmsTelemetry()): BmsTelemetry {
        if (payload.size < 16) return base

        val n = payload[0].toInt() and 0xFF
        if (n !in 1..32 || n + 1 >= payload.size) return base

        val cellStates = (1..n).map { payload[it].toInt() and 0xFF }
        val t = payload[n + 1].toInt() and 0xFF
        val statusBase = n + t + 2
        if (t > 16 || statusBase + 7 >= payload.size) return base

        val operatingModeByte = payload[statusBase + 3].toInt() and 0xFF
        val status1 = payload[statusBase + 4].toInt() and 0xFF
        val status2 = payload[statusBase + 5].toInt() and 0xFF
        val mosfetByte = payload[statusBase + 6].toInt() and 0xFF

        val problemCode = ((status1 shl 8) or status2).toLong()
        val chargeMosfetOn = (mosfetByte and 0x02) != 0
        val dischargeMosfetOn = (mosfetByte and 0x04) != 0
        val heaterOn = if ((mosfetByte and 0x08) != 0) true else base.heaterOn

        val warningCode = if (statusBase + 12 < payload.size) {
            val w1 = payload[statusBase + 11].toInt() and 0xFF
            val w2 = payload[statusBase + 12].toInt() and 0xFF
            (w1 shl 8) or w2
        } else 0

        val balancingCells = mutableSetOf<Int>()
        val balStart = statusBase + 13
        val balByteCount = ceil(n / 8.0).toInt()
        if (balStart + balByteCount <= payload.size) {
            for (k in 0 until balByteCount) {
                val b = payload[balStart + k].toInt() and 0xFF
                for (bit in 0 until 8) {
                    val cellIdx = k * 8 + bit + 1
                    if (cellIdx <= n && (b and (1 shl bit)) != 0) {
                        balancingCells.add(cellIdx)
                    }
                }
            }
        }

        val protections = decodeTdtProtectionFlags(status1, status2)
        val warnings = decodeTdtWarningFlags(warningCode)
        val opMode = when (operatingModeByte) {
            0x00 -> "Standby"
            0x01 -> "Charging"
            0x02 -> "Discharging"
            0x03 -> "Sleep / Low Power"
            else -> "Mode 0x%02X".format(operatingModeByte)
        }

        val rawHex = "S1:%02X S2:%02X FET:%02X W:%04X".format(status1, status2, mosfetByte, warningCode)

        return base.copy(
            timestampMs = System.currentTimeMillis(),
            protocolUsed = BmsProtocolType.TDT,
            cellStates = cellStates,
            balancingCells = balancingCells,
            balancerActive = balancingCells.isNotEmpty(),
            chargeMosfetOn = chargeMosfetOn,
            dischargeMosfetOn = dischargeMosfetOn,
            heaterOn = heaterOn,
            operatingMode = opMode,
            problemCode = problemCode,
            warningCode = warningCode,
            activeProtections = protections,
            activeWarnings = warnings,
            rawStatusHex = rawHex
        )
    }

    fun parseAsciiInfo(payload: ByteArray): String? {
        val text = payload
            .filter { it in 0x20..0x7E }
            .map { it.toInt().toChar() }
            .joinToString("")
            .trim()
        return text.takeIf { it.isNotEmpty() }
    }

    private fun decodeTdtProtectionFlags(status1: Int, status2: Int): List<String> {
        val list = mutableListOf<String>()
        if ((status1 and 0x01) != 0) list.add("Cell Overvoltage Protection")
        if ((status1 and 0x02) != 0) list.add("Cell Undervoltage Protection")
        if ((status1 and 0x04) != 0) list.add("Pack Overvoltage Protection")
        if ((status1 and 0x08) != 0) list.add("Pack Undervoltage Protection")
        if ((status1 and 0x10) != 0) list.add("Charge Overcurrent Protection")
        if ((status1 and 0x20) != 0) list.add("Discharge Overcurrent Protection")
        if ((status1 and 0x40) != 0) list.add("Short Circuit Protection")
        if ((status1 and 0x80) != 0) list.add("Charge Over-Temperature")

        if ((status2 and 0x01) != 0) list.add("Charge Under-Temperature")
        if ((status2 and 0x02) != 0) list.add("Discharge Over-Temperature")
        if ((status2 and 0x04) != 0) list.add("Discharge Under-Temperature")
        if ((status2 and 0x08) != 0) list.add("MOSFET Over-Temperature")
        if ((status2 and 0x10) != 0) list.add("Ambient Over-Temperature")
        if ((status2 and 0x20) != 0) list.add("Cell Imbalance Protection")
        if ((status2 and 0x40) != 0) list.add("Hardware / AFE Fault")
        if ((status2 and 0x80) != 0) list.add("Low SoC Protection")
        return list
    }

    private fun decodeTdtWarningFlags(warningCode: Int): List<String> {
        if (warningCode == 0) return emptyList()
        val list = mutableListOf<String>()
        if ((warningCode and 0x0001) != 0) list.add("Cell High Voltage Warning")
        if ((warningCode and 0x0002) != 0) list.add("Cell Low Voltage Warning")
        if ((warningCode and 0x0004) != 0) list.add("Pack High Voltage Warning")
        if ((warningCode and 0x0008) != 0) list.add("Pack Low Voltage Warning")
        if ((warningCode and 0x0010) != 0) list.add("Charge High Current Warning")
        if ((warningCode and 0x0020) != 0) list.add("Discharge High Current Warning")
        if ((warningCode and 0x0040) != 0) list.add("High Temperature Warning")
        if ((warningCode and 0x0080) != 0) list.add("Low Temperature Warning")
        if ((warningCode and 0x0100) != 0) list.add("MOSFET High Temp Warning")
        if ((warningCode and 0x0200) != 0) list.add("Low Capacity Warning")
        if (list.isEmpty()) list.add("BMS Warning 0x%04X".format(warningCode))
        return list
    }
}
