package com.example.ble.protocol

import com.example.ble.protocol.CrcUtils.dalyChecksum
import com.example.ble.protocol.CrcUtils.readUInt16BE
import com.example.ble.protocol.CrcUtils.readUInt32BE
import com.example.model.BmsProtocolType
import com.example.model.BmsTelemetry

/**
 * Daly Smart BMS BLE protocol matching patman15/aiobmsble (daly_bms.py).
 * Uses 13-byte fixed frames over service 0xFFF0 (RX 0xFFF1, TX 0xFFF2).
 */
object DalyBmsProtocol {

    const val HEAD: Byte = 0xA5.toByte()
    const val HOST_ADDR: Byte = 0x40.toByte()
    const val BMS_ADDR: Byte = 0x01.toByte()
    const val FRAME_LEN = 13

    const val CMD_SOC: Byte = 0x90.toByte()
    const val CMD_MOS_STATUS: Byte = 0x93.toByte()
    const val CMD_STATUS_INFO: Byte = 0x94.toByte()
    const val CMD_CELL_VOLTAGES: Byte = 0x95.toByte()
    const val CMD_TEMPERATURES: Byte = 0x96.toByte()
    const val CMD_CELL_BALANCE: Byte = 0x97.toByte()
    const val CMD_FAILURE_CODES: Byte = 0x98.toByte()

    fun buildCommand(cmd: Byte): ByteArray {
        val frame = ByteArray(FRAME_LEN)
        frame[0] = HEAD
        frame[1] = HOST_ADDR
        frame[2] = cmd
        frame[3] = 0x08
        frame[12] = dalyChecksum(frame, 0, 12).toByte()
        return frame
    }

    data class ParsedFrame(
        val cmd: Byte,
        val payload: ByteArray,
        val checksumValid: Boolean,
        val rawFrame: ByteArray
    )

    class FrameAssembler {
        private val buffer = ArrayList<Byte>(64)

        fun reset() {
            buffer.clear()
        }

        fun append(chunk: ByteArray): List<ParsedFrame> {
            val frames = mutableListOf<ParsedFrame>()
            for (b in chunk) {
                if (buffer.isEmpty()) {
                    if (b == HEAD) buffer.add(b)
                } else {
                    buffer.add(b)
                }

                if (buffer.size == FRAME_LEN) {
                    val raw = buffer.toByteArray()
                    buffer.clear()
                    val expected = dalyChecksum(raw, 0, 12)
                    val actual = raw[12].toInt() and 0xFF
                    if (raw[3] == 0x08.toByte()) {
                        frames.add(
                            ParsedFrame(
                                cmd = raw[2],
                                payload = raw.copyOfRange(4, 12),
                                checksumValid = expected == actual,
                                rawFrame = raw
                            )
                        )
                    }
                }
            }
            return frames
        }
    }

    fun parseFrame(
        frame: ParsedFrame,
        base: BmsTelemetry,
        cellAccumulator: MutableMap<Int, Double>,
        tempAccumulator: MutableMap<Int, Double>
    ): BmsTelemetry {
        val p = frame.payload
        if (p.size < 8) return base

        return when (frame.cmd) {
            CMD_SOC -> {
                val voltage = readUInt16BE(p, 0) / 10.0
                val current = (readUInt16BE(p, 4) - 30000) / 10.0
                val soc = (readUInt16BE(p, 6) / 10.0).coerceIn(0.0, 100.0)
                base.copy(
                    timestampMs = System.currentTimeMillis(),
                    protocolUsed = BmsProtocolType.DALY,
                    packVoltage = voltage,
                    current = current,
                    socPercent = soc
                )
            }

            CMD_MOS_STATUS -> {
                val stateByte = p[0].toInt() and 0xFF
                val chargeMos = (p[1].toInt() and 0xFF) != 0
                val dischargeMos = (p[2].toInt() and 0xFF) != 0
                val cycles = p[3].toInt() and 0xFF
                val remAh = readUInt32BE(p, 4) / 1000.0
                val opMode = when (stateByte) {
                    0 -> "Standby"
                    1 -> "Charging"
                    2 -> "Discharging"
                    else -> "Mode $stateByte"
                }
                base.copy(
                    timestampMs = System.currentTimeMillis(),
                    protocolUsed = BmsProtocolType.DALY,
                    chargeMosfetOn = chargeMos,
                    dischargeMosfetOn = dischargeMos,
                    cycles = if (cycles > 0) cycles else base.cycles,
                    remainingCapacityAh = remAh,
                    operatingMode = opMode
                )
            }

            CMD_STATUS_INFO -> {
                val cells = p[0].toInt() and 0xFF
                val temps = p[1].toInt() and 0xFF
                val cycles = readUInt16BE(p, 5)
                base.copy(
                    timestampMs = System.currentTimeMillis(),
                    protocolUsed = BmsProtocolType.DALY,
                    cellCount = if (cells in 1..32) cells else base.cellCount,
                    cycles = if (cycles > 0) cycles else base.cycles
                )
            }

            CMD_CELL_VOLTAGES -> {
                val frameNo = p[0].toInt() and 0xFF
                if (frameNo in 1..16) {
                    val startCell = (frameNo - 1) * 3
                    for (i in 0 until 3) {
                        val idx = startCell + i
                        val mv = readUInt16BE(p, 1 + i * 2)
                        if (mv in 500..5000 && (base.cellCount == 0 || idx < base.cellCount)) {
                            cellAccumulator[idx] = mv / 1000.0
                        }
                    }
                }
                val ordered = cellAccumulator.entries.sortedBy { it.key }.map { it.value }
                base.copy(
                    timestampMs = System.currentTimeMillis(),
                    protocolUsed = BmsProtocolType.DALY,
                    cellCount = maxOf(base.cellCount, ordered.size),
                    cellVoltages = ordered
                )
            }

            CMD_TEMPERATURES -> {
                val frameNo = p[0].toInt() and 0xFF
                if (frameNo in 1..4) {
                    val startTemp = (frameNo - 1) * 7
                    for (i in 0 until 7) {
                        val raw = p[1 + i].toInt() and 0xFF
                        if (raw in 1..200) {
                            tempAccumulator[startTemp + i] = (raw - 40).toDouble()
                        }
                    }
                }
                val ordered = tempAccumulator.entries.sortedBy { it.key }.map { it.value }
                base.copy(
                    timestampMs = System.currentTimeMillis(),
                    protocolUsed = BmsProtocolType.DALY,
                    temperaturesC = ordered,
                    temperatureLabels = ordered.indices.map { "Temp ${it + 1}" }
                )
            }

            CMD_CELL_BALANCE -> {
                val balCells = mutableSetOf<Int>()
                for (byteIdx in 0 until 6) {
                    val b = p[byteIdx].toInt() and 0xFF
                    for (bit in 0 until 8) {
                        val cellNum = byteIdx * 8 + bit + 1
                        if (cellNum <= (base.cellCount.takeIf { it > 0 } ?: 16) && (b and (1 shl bit)) != 0) {
                            balCells.add(cellNum)
                        }
                    }
                }
                base.copy(
                    timestampMs = System.currentTimeMillis(),
                    protocolUsed = BmsProtocolType.DALY,
                    balancingCells = balCells,
                    balancerActive = balCells.isNotEmpty()
                )
            }

            CMD_FAILURE_CODES -> {
                val high = readUInt32BE(p, 0)
                val low = readUInt32BE(p, 4)
                val combined = (high shl 32) or low
                val faults = decodeDalyFailures(p)
                base.copy(
                    timestampMs = System.currentTimeMillis(),
                    protocolUsed = BmsProtocolType.DALY,
                    problemCode = combined,
                    activeProtections = faults,
                    rawStatusHex = "ERR:%08X%08X".format(high, low)
                )
            }

            else -> base
        }
    }

    private fun decodeDalyFailures(p: ByteArray): List<String> {
        val list = mutableListOf<String>()
        val b0 = p[0].toInt() and 0xFF
        val b1 = p[1].toInt() and 0xFF
        val b2 = p[2].toInt() and 0xFF
        val b3 = p[3].toInt() and 0xFF
        val b4 = p[4].toInt() and 0xFF

        if ((b0 and 0x03) != 0) list.add("Cell Overvoltage")
        if ((b0 and 0x0C) != 0) list.add("Cell Undervoltage")
        if ((b0 and 0x30) != 0) list.add("Pack Overvoltage")
        if ((b0 and 0xC0) != 0) list.add("Pack Undervoltage")
        if ((b1 and 0x03) != 0) list.add("Charge Over-Temperature")
        if ((b1 and 0x0C) != 0) list.add("Charge Under-Temperature")
        if ((b1 and 0x30) != 0) list.add("Discharge Over-Temperature")
        if ((b1 and 0xC0) != 0) list.add("Discharge Under-Temperature")
        if ((b2 and 0x03) != 0) list.add("Charge Overcurrent")
        if ((b2 and 0x0C) != 0) list.add("Discharge Overcurrent")
        if ((b2 and 0x30) != 0) list.add("SoC High Alarm")
        if ((b2 and 0xC0) != 0) list.add("SoC Low Alarm")
        if ((b3 and 0x03) != 0) list.add("Cell Voltage Differential Fault")
        if ((b3 and 0x0C) != 0) list.add("Temperature Differential Fault")
        if ((b4 and 0x01) != 0) list.add("Charge MOS Over-Temperature")
        if ((b4 and 0x02) != 0) list.add("Discharge MOS Over-Temperature")
        return list
    }
}
