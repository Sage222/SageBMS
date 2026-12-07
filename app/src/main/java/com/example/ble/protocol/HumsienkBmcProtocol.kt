package com.example.ble.protocol

import com.example.ble.protocol.CrcUtils.readInt16BE
import com.example.ble.protocol.CrcUtils.readUInt16BE
import com.example.ble.protocol.CrcUtils.readUInt16LE
import com.example.model.BmsProtocolType
import com.example.model.BmsTelemetry

/**
 * Strictly READ-ONLY HumsiENK BMC (0xAA) BLE protocol implementation for HS* batteries
 * advertising GATT service 0x0001 (TX 0x0002, RX 0x0003) or 0xFFF0.
 *
 * Frame layout:
 *   [0xAA] [CMD] [LEN] [PAYLOAD (LEN bytes)] [SUM_LO] [SUM_HI]
 * where SUM = (CMD + LEN + sum(PAYLOAD)) & 0xFFFF.
 *
 * Only read-only telemetry queries (0x20, 0x21, 0x22) are constructed or sent.
 */
object HumsienkBmcProtocol {

    const val HEAD: Byte = 0xAA.toByte()

    const val CMD_STATUS: Byte = 0x20
    const val CMD_PACK_INFO: Byte = 0x21
    const val CMD_CELL_VOLTAGES: Byte = 0x22

    val REQ_STATUS: ByteArray = buildReadCommand(CMD_STATUS)
    val REQ_PACK_INFO: ByteArray = buildReadCommand(CMD_PACK_INFO)
    val REQ_CELL_VOLTAGES: ByteArray = buildReadCommand(CMD_CELL_VOLTAGES)

    fun buildReadCommand(cmd: Byte): ByteArray {
        require(cmd == CMD_STATUS || cmd == CMD_PACK_INFO || cmd == CMD_CELL_VOLTAGES) {
            "Only read-only telemetry commands (0x20, 0x21, 0x22) are permitted."
        }
        val sum = cmd.toInt() and 0xFF
        return byteArrayOf(
            HEAD,
            cmd,
            0x00,
            (sum and 0xFF).toByte(),
            ((sum shr 8) and 0xFF).toByte()
        )
    }

    data class ParsedFrame(
        val cmd: Byte,
        val payload: ByteArray,
        val checksumValid: Boolean,
        val rawFrame: ByteArray
    )

    class FrameAssembler {
        private val buffer = ArrayList<Byte>(128)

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

                if (buffer.size >= 5) {
                    val dataLen = buffer[2].toInt() and 0xFF
                    if (dataLen > 200) {
                        buffer.clear()
                        continue
                    }
                    val expectedTotal = 3 + dataLen + 2
                    if (buffer.size == expectedTotal) {
                        val raw = buffer.toByteArray()
                        buffer.clear()
                        val computedSum = computeSum(raw, 1, 2 + dataLen)
                        val rxLe = readUInt16LE(raw, 3 + dataLen)
                        val rxBe = readUInt16BE(raw, 3 + dataLen)
                        val payload = if (dataLen > 0) raw.copyOfRange(3, 3 + dataLen) else ByteArray(0)
                        frames.add(
                            ParsedFrame(
                                cmd = raw[1],
                                payload = payload,
                                checksumValid = (computedSum == rxLe) || (computedSum == rxBe),
                                rawFrame = raw
                            )
                        )
                    } else if (buffer.size > expectedTotal) {
                        buffer.clear()
                    }
                }
            }
            return frames
        }

        private fun computeSum(data: ByteArray, offset: Int, length: Int): Int {
            var sum = 0
            for (i in offset until (offset + length).coerceAtMost(data.size)) {
                sum += data[i].toInt() and 0xFF
            }
            return sum and 0xFFFF
        }
    }

    /**
     * Parses 0x20 status frame: MOSFETs, heater, warnings/protections, and 24-bit balancing bitmap (bytes 8..10).
     */
    fun parseStatusPayload(payload: ByteArray, base: BmsTelemetry = BmsTelemetry()): BmsTelemetry {
        if (payload.size < 11) return base

        val mosfetFlags = readUInt16LE(payload, 0)
        val chargeMos = (mosfetFlags and 0x01) != 0
        val dischargeMos = (mosfetFlags and 0x02) != 0
        val heaterOn = (payload[2].toInt() and 0xFF) != 0

        var problemCode = 0L
        for (i in 3..7) {
            problemCode = problemCode or ((payload[i].toLong() and 0xFFL) shl ((i - 3) * 8))
        }

        val balMask = (payload[8].toInt() and 0xFF) or
            ((payload[9].toInt() and 0xFF) shl 8) or
            ((payload[10].toInt() and 0xFF) shl 16)
        val balancingCells = mutableSetOf<Int>()
        for (bit in 0 until 24) {
            if ((balMask and (1 shl bit)) != 0) {
                balancingCells.add(bit + 1)
            }
        }

        val protections = decodeBmcProtections(problemCode)
        val rawHex = "MOS:%04X HTR:%02X ERR:%010X BAL:%06X".format(
            mosfetFlags,
            payload[2].toInt() and 0xFF,
            problemCode,
            balMask
        )

        return base.copy(
            timestampMs = System.currentTimeMillis(),
            protocolUsed = BmsProtocolType.HUMSIENK_BMC,
            chargeMosfetOn = chargeMos,
            dischargeMosfetOn = dischargeMos,
            heaterOn = heaterOn,
            balancingCells = balancingCells,
            balancerActive = balancingCells.isNotEmpty(),
            problemCode = problemCode,
            activeProtections = protections,
            rawStatusHex = rawHex
        )
    }

    /**
     * Parses 0x21 pack info frame: pack voltage, signed current, SoC, SoH, capacities, cycles, temperatures.
     */
    fun parsePackInfoPayload(payload: ByteArray, base: BmsTelemetry = BmsTelemetry()): BmsTelemetry {
        if (payload.size < 12) return base

        val vBe = readUInt16BE(payload, 0) / 100.0
        val vLe = readUInt16LE(payload, 0) / 100.0
        val useLittleEndian = vLe in 8.0..75.0 && vBe !in 8.0..75.0

        val voltage = if (useLittleEndian) vLe else vBe
        if (voltage !in 4.0..85.0) return base

        val rawCurrent = if (useLittleEndian) {
            val u = readUInt16LE(payload, 2)
            if (u >= 0x8000) u - 0x10000 else u
        } else {
            readInt16BE(payload, 2)
        }
        val current = rawCurrent / 10.0
        val soc = (payload[4].toInt() and 0xFF).toDouble().coerceIn(0.0, 100.0)
        val sohRaw = payload[5].toInt() and 0xFF
        val soh = if (sohRaw in 1..100) sohRaw.toDouble() else base.sohPercent

        val remRaw = if (useLittleEndian) readUInt16LE(payload, 6) else readUInt16BE(payload, 6)
        val fullRaw = if (useLittleEndian) readUInt16LE(payload, 8) else readUInt16BE(payload, 8)
        val cycles = if (useLittleEndian) readUInt16LE(payload, 10) else readUInt16BE(payload, 10)

        val remAh = remRaw / 10.0
        val fullAh = if (fullRaw > 0) fullRaw / 10.0 else base.fullCapacityAh

        val temps = mutableListOf<Double>()
        val tempLabels = mutableListOf<String>()
        var pos = 12
        var idx = 0
        while (pos + 2 <= payload.size && idx < 8) {
            val rawT = if (useLittleEndian) readUInt16LE(payload, pos) else readUInt16BE(payload, pos)
            val c = decodeBmcTemp(rawT)
            if (c != null) {
                temps.add(c)
                tempLabels.add(
                    when (idx) {
                        0 -> "MOSFET"
                        1 -> "Ambient"
                        else -> "Cell Temp ${idx - 1}"
                    }
                )
            }
            pos += 2
            idx++
        }

        return base.copy(
            timestampMs = System.currentTimeMillis(),
            protocolUsed = BmsProtocolType.HUMSIENK_BMC,
            packVoltage = voltage,
            current = current,
            socPercent = soc,
            sohPercent = soh,
            remainingCapacityAh = remAh,
            fullCapacityAh = fullAh,
            designCapacityAh = fullAh ?: base.designCapacityAh,
            cycles = cycles,
            temperaturesC = if (temps.isNotEmpty()) temps else base.temperaturesC,
            temperatureLabels = if (temps.isNotEmpty()) tempLabels else base.temperatureLabels
        )
    }

    /**
     * Parses 0x22 individual cell voltages frame (sequential 16-bit mV entries).
     */
    fun parseCellVoltagesPayload(payload: ByteArray, base: BmsTelemetry = BmsTelemetry()): BmsTelemetry {
        val count = payload.size / 2
        if (count !in 1..32) return base

        val beCells = (0 until count).map { readUInt16BE(payload, it * 2) / 1000.0 }
        val leCells = (0 until count).map { readUInt16LE(payload, it * 2) / 1000.0 }

        val beValid = beCells.count { it in 1.5..4.5 }
        val leValid = leCells.count { it in 1.5..4.5 }
        val chosen = if (leValid > beValid) leCells else beCells
        val filtered = chosen.filter { it in 1.5..4.5 }
        if (filtered.isEmpty()) return base

        return base.copy(
            timestampMs = System.currentTimeMillis(),
            protocolUsed = BmsProtocolType.HUMSIENK_BMC,
            cellCount = filtered.size,
            cellVoltages = filtered
        )
    }

    private fun decodeBmcTemp(raw: Int): Double? {
        if (raw == 0 || raw == 0xFFFF) return null
        val kelvin = (raw - 2730) / 10.0
        if (kelvin in -40.0..120.0) return kelvin
        val offset40 = (raw / 10.0) - 40.0
        if (offset40 in -40.0..120.0) return offset40
        val direct40 = raw - 40.0
        if (direct40 in -40.0..120.0) return direct40
        return null
    }

    private fun decodeBmcProtections(bits: Long): List<String> {
        if (bits == 0L) return emptyList()
        val list = mutableListOf<String>()
        if ((bits and (1L shl 0)) != 0L) list.add("Cell Overvoltage")
        if ((bits and (1L shl 1)) != 0L) list.add("Cell Undervoltage")
        if ((bits and (1L shl 2)) != 0L) list.add("Pack Overvoltage")
        if ((bits and (1L shl 3)) != 0L) list.add("Pack Undervoltage")
        if ((bits and (1L shl 4)) != 0L) list.add("Charge Overcurrent")
        if ((bits and (1L shl 5)) != 0L) list.add("Discharge Overcurrent")
        if ((bits and (1L shl 6)) != 0L) list.add("Short Circuit")
        if ((bits and (1L shl 7)) != 0L) list.add("Charge Over-Temperature")
        if ((bits and (1L shl 8)) != 0L) list.add("Charge Under-Temperature")
        if ((bits and (1L shl 9)) != 0L) list.add("Discharge Over-Temperature")
        if ((bits and (1L shl 10)) != 0L) list.add("Discharge Under-Temperature")
        if ((bits and (1L shl 11)) != 0L) list.add("MOSFET Over-Temperature")
        if (list.isEmpty()) list.add("BMS Protection 0x%X".format(bits))
        return list
    }
}
