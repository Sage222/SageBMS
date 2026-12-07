package com.example.ble.protocol

import com.example.ble.protocol.CrcUtils.jbdChecksum
import com.example.ble.protocol.CrcUtils.readInt16BE
import com.example.ble.protocol.CrcUtils.readUInt16BE
import com.example.model.BmsProtocolType
import com.example.model.BmsTelemetry

/**
 * JBD / Jiabaida (Xiaoxiang) BMS BLE protocol matching patman15/aiobmsble (jbd_bms.py).
 * Commonly found on 12V/24V LiFePO4 packs advertising service 0xFF00 (RX 0xFF01, TX 0xFF02).
 */
object JbdBmsProtocol {

    const val HEAD: Byte = 0xDD.toByte()
    const val TAIL: Byte = 0x77.toByte()

    const val CMD_BASIC_INFO: Byte = 0x03
    const val CMD_CELL_VOLTAGES: Byte = 0x04
    const val CMD_DEVICE_NAME: Byte = 0x05

    val REQ_BASIC_INFO: ByteArray = byteArrayOf(0xDD.toByte(), 0xA5.toByte(), 0x03, 0x00, 0xFF.toByte(), 0xFD.toByte(), 0x77)
    val REQ_CELL_VOLTAGES: ByteArray = byteArrayOf(0xDD.toByte(), 0xA5.toByte(), 0x04, 0x00, 0xFF.toByte(), 0xFC.toByte(), 0x77)
    val REQ_DEVICE_NAME: ByteArray = byteArrayOf(0xDD.toByte(), 0xA5.toByte(), 0x05, 0x00, 0xFF.toByte(), 0xFB.toByte(), 0x77)

    data class ParsedFrame(
        val cmd: Byte,
        val status: Int,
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
            val result = mutableListOf<ParsedFrame>()
            for (b in chunk) {
                if (buffer.isEmpty()) {
                    if (b == HEAD) buffer.add(b)
                } else {
                    buffer.add(b)
                }

                if (buffer.size >= 7) {
                    val dataLen = buffer[3].toInt() and 0xFF
                    val expectedTotal = 4 + dataLen + 3
                    if (buffer.size == expectedTotal) {
                        val raw = buffer.toByteArray()
                        buffer.clear()
                        if (raw.last() == TAIL) {
                            val cmd = raw[1]
                            val status = raw[2].toInt() and 0xFF
                            val payload = raw.copyOfRange(4, 4 + dataLen)
                            val expectedCrc = jbdChecksum(raw, 2, 2 + dataLen)
                            val actualCrc = readUInt16BE(raw, 4 + dataLen)
                            result.add(
                                ParsedFrame(
                                    cmd = cmd,
                                    status = status,
                                    payload = payload,
                                    checksumValid = expectedCrc == actualCrc,
                                    rawFrame = raw
                                )
                            )
                        }
                    } else if (buffer.size > expectedTotal || buffer.size > 280) {
                        buffer.clear()
                    }
                }
            }
            return result
        }
    }

    /**
     * Parses JBD 0x03 Basic Info payload:
     * 0..1 voltage (/100 V), 2..3 signed current (/100 A), 4..5 rem cap (/100 Ah),
     * 6..7 nominal cap (/100 Ah), 8..9 cycles, 10..11 prod date, 12..13 bal low,
     * 14..15 bal high, 16..17 protection bits, 18 sw version, 19 SoC %,
     * 20 MOSFET flags, 21 cell count, 22 NTC count, 23+ NTC temps ((raw-2731)/10 °C).
     */
    fun parseBasicInfo(payload: ByteArray, base: BmsTelemetry = BmsTelemetry()): BmsTelemetry {
        if (payload.size < 23) return base

        val voltage = readUInt16BE(payload, 0) / 100.0
        val current = readInt16BE(payload, 2) / 100.0
        val remAh = readUInt16BE(payload, 4) / 100.0
        val nomAh = readUInt16BE(payload, 6) / 100.0
        val cycles = readUInt16BE(payload, 8)
        val prodDateRaw = readUInt16BE(payload, 10)
        val balLow = readUInt16BE(payload, 12)
        val balHigh = readUInt16BE(payload, 14)
        val protectionBits = readUInt16BE(payload, 16)
        val swVerByte = payload[18].toInt() and 0xFF
        val soc = (payload[19].toInt() and 0xFF).toDouble().coerceIn(0.0, 100.0)
        val mosfetByte = payload[20].toInt() and 0xFF
        val cellCount = payload[21].toInt() and 0xFF
        val ntcCount = payload[22].toInt() and 0xFF

        val prodDay = prodDateRaw and 0x1F
        val prodMonth = (prodDateRaw shr 5) and 0x0F
        val prodYear = 2000 + (prodDateRaw shr 9)
        val prodDateStr = if (prodMonth in 1..12 && prodDay in 1..31) {
            "%04d-%02d-%02d".format(prodYear, prodMonth, prodDay)
        } else null

        val balMask = (balHigh.toLong() shl 16) or balLow.toLong()
        val balancingCells = mutableSetOf<Int>()
        for (i in 0 until cellCount.coerceAtMost(32)) {
            if ((balMask and (1L shl i)) != 0L) {
                balancingCells.add(i + 1)
            }
        }

        val temps = mutableListOf<Double>()
        val tempLabels = mutableListOf<String>()
        for (i in 0 until ntcCount) {
            val offset = 23 + i * 2
            if (offset + 2 <= payload.size) {
                val raw = readUInt16BE(payload, offset)
                val celsius = (raw - 2731) / 10.0
                if (celsius in -50.0..150.0) {
                    temps.add(celsius)
                    tempLabels.add(if (i == 0 && ntcCount > 1) "MOSFET / NTC 1" else "NTC ${i + 1}")
                }
            }
        }

        val swVersion = "v%d.%d".format((swVerByte shr 4) and 0x0F, swVerByte and 0x0F)
        val chargeMosfetOn = (mosfetByte and 0x01) != 0
        val dischargeMosfetOn = (mosfetByte and 0x02) != 0

        return base.copy(
            timestampMs = System.currentTimeMillis(),
            protocolUsed = BmsProtocolType.JBD,
            packVoltage = voltage,
            current = current,
            socPercent = soc,
            remainingCapacityAh = remAh,
            fullCapacityAh = nomAh,
            designCapacityAh = nomAh,
            cycles = cycles,
            cellCount = cellCount,
            balancingCells = balancingCells,
            balancerActive = balancingCells.isNotEmpty(),
            temperaturesC = temps,
            temperatureLabels = tempLabels,
            chargeMosfetOn = chargeMosfetOn,
            dischargeMosfetOn = dischargeMosfetOn,
            problemCode = protectionBits.toLong(),
            activeProtections = decodeJbdProtections(protectionBits),
            softwareVersion = swVersion,
            productionDate = prodDateStr,
            rawStatusHex = "PROT:%04X FET:%02X BAL:%08X".format(protectionBits, mosfetByte, balMask)
        )
    }

    fun parseCellVoltages(payload: ByteArray, base: BmsTelemetry = BmsTelemetry()): BmsTelemetry {
        val count = payload.size / 2
        if (count == 0) return base
        val cells = ArrayList<Double>(count)
        for (i in 0 until count) {
            cells.add(readUInt16BE(payload, i * 2) / 1000.0)
        }
        return base.copy(
            timestampMs = System.currentTimeMillis(),
            protocolUsed = BmsProtocolType.JBD,
            cellCount = count,
            cellVoltages = cells
        )
    }

    fun parseDeviceName(payload: ByteArray, base: BmsTelemetry = BmsTelemetry()): BmsTelemetry {
        val text = payload
            .filter { it in 0x20..0x7E }
            .map { it.toInt().toChar() }
            .joinToString("")
            .trim()
        return if (text.isNotEmpty()) base.copy(deviceModel = text, hardwareVersion = text) else base
    }

    private fun decodeJbdProtections(bits: Int): List<String> {
        if (bits == 0) return emptyList()
        val list = mutableListOf<String>()
        if ((bits and (1 shl 0)) != 0) list.add("Cell Overvoltage")
        if ((bits and (1 shl 1)) != 0) list.add("Cell Undervoltage")
        if ((bits and (1 shl 2)) != 0) list.add("Pack Overvoltage")
        if ((bits and (1 shl 3)) != 0) list.add("Pack Undervoltage")
        if ((bits and (1 shl 4)) != 0) list.add("Charge Over-Temperature")
        if ((bits and (1 shl 5)) != 0) list.add("Charge Under-Temperature")
        if ((bits and (1 shl 6)) != 0) list.add("Discharge Over-Temperature")
        if ((bits and (1 shl 7)) != 0) list.add("Discharge Under-Temperature")
        if ((bits and (1 shl 8)) != 0) list.add("Charge Overcurrent")
        if ((bits and (1 shl 9)) != 0) list.add("Discharge Overcurrent")
        if ((bits and (1 shl 10)) != 0) list.add("Short Circuit")
        if ((bits and (1 shl 11)) != 0) list.add("Front-End IC Error")
        if ((bits and (1 shl 12)) != 0) list.add("Software Lock MOS")
        return list
    }
}
