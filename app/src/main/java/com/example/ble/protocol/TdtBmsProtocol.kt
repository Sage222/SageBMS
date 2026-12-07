package com.example.ble.protocol

import com.example.ble.protocol.CrcUtils.crc16Modbus
import com.example.ble.protocol.CrcUtils.readUInt16BE
import com.example.ble.protocol.CrcUtils.readUInt16LE
import com.example.ble.protocol.CrcUtils.readUInt32BE
import com.example.ble.protocol.CrcUtils.readUInt32LE
import com.example.model.BmsProtocolType
import com.example.model.BmsTelemetry
import kotlin.math.abs
import kotlin.math.ceil

/**
 * TDT BMS binary protocol implementation based on patman15/aiobmsble (tdt_bms.py),
 * used by HumsiENK Smart LiFePO4 batteries (HS*, HS30A3, HS4D01, etc.) and WattCycle/TDT packs.
 *
 * Strictly READ-ONLY: only read telemetry commands (0x8C, 0x8D, 0x92, 0x93) are constructed.
 * Multi-byte fields in 0x8C default to Little-Endian (matching patman15/aiobmsble tdt_bms.py)
 * with physical cross-validation (packVoltage ≈ sum(cellVoltages)) to accurately decode both
 * Little-Endian and Big-Endian TDT firmware variants, 2-byte and 1-byte temperature layouts,
 * and optional pack-ID header prefixes.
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
     * Constructs a TDT read-only request frame matching patman15/aiobmsble tdt_bms.py `_cmd()`:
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
     * Supports standard 8-byte header ([head, ver, sub, ctrl, unused, cmd, len0, len1]) with
     * both Little-Endian and Big-Endian payload length fields, 7-byte compact variants, and
     * CRC-16/MODBUS verified extraction.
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
            if (bytes.last() != TAIL) return null

            // 1. Standard 8-byte header: [0]=head, [1]=ver, [2]=sub, [3]=ctrl, [4]=unused, [5]=cmd, [6..7]=len
            // Check BOTH Little-Endian and Big-Endian length encodings.
            val payloadLenLE8 = readUInt16LE(bytes, 6)
            val payloadLenBE8 = readUInt16BE(bytes, 6)
            if ((payloadLenLE8 in 1..400 && bytes.size == 8 + payloadLenLE8 + 3) ||
                (payloadLenBE8 in 1..400 && bytes.size == 8 + payloadLenBE8 + 3)
            ) {
                val frame = buildParsedFrame(bytes, cmdIndex = 5, payloadStart = 8)
                buffer.clear()
                return frame
            }

            // 2. Secondary compact layout (7-byte header: [0]=head, [1]=ver, [2..3]=cmd, [4..5]=len, [6]=addr)
            val payloadLenLE7 = readUInt16LE(bytes, 4)
            val payloadLenBE7 = readUInt16BE(bytes, 4)
            val isCompactCmd = bytes[3] == CMD_ANALOG || bytes[3] == CMD_WARNING ||
                bytes[3] == CMD_VERSION || bytes[3] == CMD_MODEL
            if (isCompactCmd && (
                    (payloadLenLE7 in 1..400 && bytes.size == 7 + payloadLenLE7 + 3) ||
                        (payloadLenBE7 in 1..400 && bytes.size == 7 + payloadLenBE7 + 3)
                    )
            ) {
                val frame = buildParsedFrame(bytes, cmdIndex = 3, payloadStart = 7)
                buffer.clear()
                return frame
            }

            // 3. Fallback: buffer ends with TAIL and matches valid Modbus CRC-16 over bytes[0..len-4]
            val computed = crc16Modbus(bytes, 0, bytes.size - 3)
            val rxLe = readUInt16LE(bytes, bytes.size - 3)
            val rxBe = readUInt16BE(bytes, bytes.size - 3)
            if (computed == rxLe || computed == rxBe) {
                val cmdIndex = when {
                    bytes[5] == CMD_ANALOG || bytes[5] == CMD_WARNING ||
                        bytes[5] == CMD_VERSION || bytes[5] == CMD_MODEL -> 5
                    isCompactCmd -> 3
                    else -> 5
                }
                val payloadStart = if (cmdIndex == 3) 7 else 8
                val payload = if (payloadStart < bytes.size - 3) {
                    bytes.copyOfRange(payloadStart, bytes.size - 3)
                } else {
                    ByteArray(0)
                }
                val frame = ParsedFrame(
                    head = bytes[0],
                    cmd = bytes[cmdIndex],
                    payload = payload,
                    crcValid = true,
                    rawFrame = bytes
                )
                buffer.clear()
                return frame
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
     *
     * Also guards against two's-complement firmware variants where small negative values
     * (e.g., 0xFFCE = -50) would otherwise decode as -1633.4 A under sign+magnitude.
     */
    fun decodeCurrent(rawUInt16: Int): Double {
        val u = rawUInt16 and 0xFFFF
        val isNegative = (u and 0x8000) != 0
        val isTenthAmp = (u and 0x4000) != 0
        val magnitude = u and 0x3FFF

        // Two's-complement negative current guard (impossible for a BMS to discharge > 1000 A)
        if (isNegative && isTenthAmp && magnitude > 10000) {
            val signed = u - 0x10000
            return signed / 100.0
        }

        val amps = if (isTenthAmp) magnitude / 10.0 else magnitude.toDouble()
        return if (isNegative) -amps else amps
    }

    /**
     * Decodes 16-bit TDT temperature register:
     * - Standard TDT: (raw - 2730) / 10.0 °C (Kelvin × 10)
     * - Alternate 0.1°C offset: (raw - 500) / 10.0 °C
     * - Alternate 1°C offset: raw - 50.0 °C
     */
    fun decodeTemperature(rawUInt16: Int): Double? {
        val u = rawUInt16 and 0xFFFF
        if (u == 0 || u == 0xFFFF) return null
        val kelvinC = (u - 2730) / 10.0
        if (kelvinC in -45.0..125.0) return kelvinC
        val tenthOffsetC = (u - 500) / 10.0
        if (tenthOffsetC in -45.0..125.0) return tenthOffsetC
        val offsetC = u - 50.0
        return if (u in 1..180 && offsetC in -45.0..125.0) offsetC else null
    }

    /**
     * Decodes 8-bit TDT temperature register (raw - 50.0 °C).
     */
    fun decodeTemperatureByte(rawByte: Int): Double? {
        val u = rawByte and 0xFF
        if (u == 0 || u == 0xFF) return null
        val c = u - 50.0
        return if (c in -45.0..125.0) c else null
    }

    private data class AnalogCandidate(
        val score: Int,
        val telemetry: BmsTelemetry
    )

    /**
     * Parses TDT 0x8C analog telemetry frame payload and merges into [base].
     *
     * Automatically evaluates Little-Endian (patman15/aiobmsble default) vs Big-Endian,
     * 2-byte vs 1-byte temperature sensors, optional pack-ID leading byte, and summary field
     * ordering, selecting the physically consistent layout verified against sum(cellVoltages).
     */
    fun parseAnalogPayload(payload: ByteArray, base: BmsTelemetry = BmsTelemetry()): BmsTelemetry {
        if (payload.size < 16) return base

        var best: AnalogCandidate? = null

        for (cellCountOffset in intArrayOf(0, 1)) {
            if (cellCountOffset >= payload.size) continue
            val cellCount = payload[cellCountOffset].toInt() and 0xFF
            if (cellCount !in 1..32) continue

            val cellsStart = cellCountOffset + 1
            val tempCountPos = cellsStart + cellCount * 2
            if (tempCountPos >= payload.size) continue

            val tempCount = payload[tempCountPos].toInt() and 0xFF
            if (tempCount > 16) continue
            val tempsStart = tempCountPos + 1

            for (littleEndian in booleanArrayOf(true, false)) {
                val cells = ArrayList<Double>(cellCount)
                var cellsSane = true
                for (i in 0 until cellCount) {
                    val mv = readU16(payload, cellsStart + i * 2, littleEndian)
                    val v = mv / 1000.0
                    if (v !in 0.5..5.0) {
                        cellsSane = false
                        break
                    }
                    cells.add(v)
                }
                if (!cellsSane) continue

                val cellsSum = cells.sum()
                val minCell = cells.minOrNull() ?: 0.0
                val maxCell = cells.maxOrNull() ?: 0.0
                val allCellsLiFePo4Range = cells.all { it in 1.8..4.35 }

                for (tempWidth in intArrayOf(2, 1)) {
                    val tempsEnd = tempsStart + tempCount * tempWidth
                    if (tempsEnd + 14 > payload.size) continue

                    val temps = mutableListOf<Double>()
                    val tempLabels = mutableListOf<String>()
                    var validTempCount = 0
                    for (i in 0 until tempCount) {
                        val decoded = if (tempWidth == 2) {
                            decodeTemperature(readU16(payload, tempsStart + i * 2, littleEndian))
                        } else {
                            decodeTemperatureByte(payload[tempsStart + i].toInt() and 0xFF)
                        }
                        if (decoded != null) {
                            validTempCount++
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

                    for (extraSkip in intArrayOf(0, 1, 2)) {
                        val summaryStart = tempsEnd + extraSkip
                        if (summaryStart + 14 > payload.size) continue

                        for (voltageFirst in booleanArrayOf(false, true)) {
                            val currentRaw = if (voltageFirst) {
                                readU16(payload, summaryStart + 2, littleEndian)
                            } else {
                                readU16(payload, summaryStart, littleEndian)
                            }
                            val voltageRaw = if (voltageFirst) {
                                readU16(payload, summaryStart, littleEndian)
                            } else {
                                readU16(payload, summaryStart + 2, littleEndian)
                            }

                            val (voltage, voltageScale) = resolvePackVoltage(voltageRaw, cellsSum)
                            val voltageRelDiff = if (cellsSum > 0.1) {
                                abs(voltage - cellsSum) / cellsSum
                            } else 1.0

                            val current = decodeCurrent(currentRaw)
                            val remCapRaw = readU16(payload, summaryStart + 4, littleEndian)
                            val fullCapRaw = readU16(payload, summaryStart + 6, littleEndian)
                            val cycles = readU16(payload, summaryStart + 8, littleEndian)
                            val designCapRaw = readU16(payload, summaryStart + 10, littleEndian)

                            // Auto-detect capacity scale: standard TDT uses 0.1 Ah (/10.0),
                            // while some variants report 0.01 Ah (/100.0) when raw > 6000.
                            val capDivisor = if (
                                (fullCapRaw in 6001..65534) || (designCapRaw in 6001..65534)
                            ) 100.0 else 10.0

                            val designCapacityAh = if (designCapRaw in 1..65534) {
                                designCapRaw / capDivisor
                            } else base.designCapacityAh
                            val remainingCapacityAh = remCapRaw / capDivisor
                            val fullCapacityAh = when {
                                fullCapRaw in 1..65534 -> fullCapRaw / capDivisor
                                else -> designCapacityAh
                            }

                            // Decode SoC & SoH (supports both standard 2-byte LE/BE and packed 1-byte)
                            val socRaw16 = readU16(payload, summaryStart + 12, littleEndian)
                            val sohRaw16 = if (summaryStart + 16 <= payload.size) {
                                readU16(payload, summaryStart + 14, littleEndian)
                            } else null

                            val isPackedSingleByteSoc = socRaw16 > 1000 &&
                                (payload[summaryStart + 12].toInt() and 0xFF) in 0..100 &&
                                (payload[summaryStart + 13].toInt() and 0xFF) in 1..100

                            val socValid: Boolean
                            val socPercent: Double
                            val sohPercent: Double?
                            if (isPackedSingleByteSoc) {
                                socPercent = (payload[summaryStart + 12].toInt() and 0xFF).toDouble()
                                sohPercent = (payload[summaryStart + 13].toInt() and 0xFF).toDouble()
                                socValid = true
                            } else {
                                socValid = socRaw16 in 0..1000
                                socPercent = if (socRaw16 > 100) {
                                    (socRaw16 / 10.0).coerceIn(0.0, 100.0)
                                } else {
                                    socRaw16.toDouble().coerceIn(0.0, 100.0)
                                }
                                sohPercent = sohRaw16?.takeIf { it in 1..1000 }?.let {
                                    if (it > 100) (it / 10.0).coerceIn(0.0, 100.0) else it.toDouble()
                                } ?: base.sohPercent
                            }

                            // Physics-based layout scoring
                            var score = 0
                            if (allCellsLiFePo4Range) score += 40
                            if ((maxCell - minCell) < 0.8) score += 15
                            score += when {
                                voltageRelDiff <= 0.05 -> 65
                                voltageRelDiff <= 0.12 -> 45
                                voltageRelDiff <= 0.25 -> 20
                                else -> -45
                            }
                            if (tempCount == 0) {
                                score += 8
                            } else if (validTempCount == tempCount) {
                                score += 22
                            } else if (validTempCount > 0) {
                                score += 8
                            } else {
                                score -= 15
                            }
                            if (socValid) score += 15 else score -= 15
                            if (sohPercent != null && sohPercent in 1.0..100.0) score += 5
                            if (fullCapacityAh != null && fullCapacityAh in 1.0..2000.0 &&
                                remainingCapacityAh <= fullCapacityAh * 1.15
                            ) {
                                score += 12
                            }
                            if (abs(current) <= 500.0) score += 8 else score -= 20

                            // Standard patman15/aiobmsble tdt_bms.py structural priors
                            if (cellCountOffset == 0) score += 6
                            if (littleEndian) score += 8
                            if (tempWidth == 2) score += 4
                            if (extraSkip == 0) score += 10
                            if (!voltageFirst) score += 4
                            if (voltageScale == 100.0) score += 4

                            if (best == null || score > best.score) {
                                // Optional extended fields in longer 0x8C frames
                                var accumulatedAh = base.accumulatedCapacityAh
                                var remainingMin = base.remainingTimeMinutes
                                var sleepMin = base.sleepTimeMinutes
                                val extPos = summaryStart + 16
                                if (extPos + 4 <= payload.size) {
                                    val accRaw = readU32(payload, extPos, littleEndian)
                                    if (accRaw in 1L..100_000_000L) accumulatedAh = accRaw / 10.0
                                }
                                if (extPos + 8 <= payload.size) {
                                    val remTimeRaw = readU32(payload, extPos + 4, littleEndian)
                                    if (remTimeRaw in 1L..525_600L) remainingMin = remTimeRaw.toInt()
                                }
                                if (extPos + 10 <= payload.size) {
                                    val sleepRaw = readU16(payload, extPos + 8, littleEndian)
                                    if (sleepRaw in 1..65534) sleepMin = sleepRaw
                                }

                                val candidateTelemetry = base.copy(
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
                                best = AnalogCandidate(score = score, telemetry = candidateTelemetry)
                            }
                        }
                    }
                }
            }
        }

        val winner = best ?: return base
        return if (winner.score >= 60) winner.telemetry else base
    }

    private fun resolvePackVoltage(voltageRaw: Int, cellsSum: Double): Pair<Double, Double> {
        val v100 = voltageRaw / 100.0
        if (cellsSum <= 0.1) return v100 to 100.0
        val v1000 = voltageRaw / 1000.0
        val v10 = voltageRaw / 10.0
        val err100 = abs(v100 - cellsSum) / cellsSum
        val err1000 = abs(v1000 - cellsSum) / cellsSum
        val err10 = abs(v10 - cellsSum) / cellsSum
        return when {
            err100 <= 0.15 -> v100 to 100.0
            err1000 < err100 && err1000 <= 0.10 -> v1000 to 1000.0
            err10 < err100 && err10 <= 0.10 -> v10 to 10.0
            else -> v100 to 100.0
        }
    }

    private fun readU16(data: ByteArray, offset: Int, littleEndian: Boolean): Int =
        if (littleEndian) readUInt16LE(data, offset) else readUInt16BE(data, offset)

    private fun readU32(data: ByteArray, offset: Int, littleEndian: Boolean): Long =
        if (littleEndian) readUInt32LE(data, offset) else readUInt32BE(data, offset)

    /**
     * Parses TDT 0x8D warning/status/MOSFET/balancing frame payload and merges into [base].
     */
    fun parseWarningPayload(payload: ByteArray, base: BmsTelemetry = BmsTelemetry()): BmsTelemetry {
        if (payload.size < 16) return base

        // Handle optional leading pack-ID byte when base.cellCount is already known
        val startOffset = if (
            base.cellCount in 3..32 &&
            (payload[0].toInt() and 0xFF) != base.cellCount &&
            (payload[1].toInt() and 0xFF) == base.cellCount
        ) 1 else 0

        val n = payload[startOffset].toInt() and 0xFF
        if (n !in 1..32 || startOffset + n + 1 >= payload.size) return base

        val cellStates = (1..n).map { payload[startOffset + it].toInt() and 0xFF }
        val t = payload[startOffset + n + 1].toInt() and 0xFF
        val statusBase = startOffset + n + t + 2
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
