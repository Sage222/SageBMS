package com.example.ble.protocol

object CrcUtils {

    /**
     * Standard CRC-16/MODBUS (polynomial 0xA001 reflected, initial value 0xFFFF).
     * Used by TDT BMS frames (patman15/aiobmsble tdt_bms.py).
     */
    fun crc16Modbus(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0xFFFF
        val end = (offset + length).coerceAtMost(data.size)
        for (i in offset until end) {
            crc = crc xor (data[i].toInt() and 0xFF)
            for (bit in 0 until 8) {
                crc = if ((crc and 0x0001) != 0) {
                    (crc ushr 1) xor 0xA001
                } else {
                    crc ushr 1
                }
            }
        }
        return crc and 0xFFFF
    }

    /**
     * JBD / Xiaoxiang BMS 16-bit two's-complement checksum:
     * (0x10000 - sum(bytes)) & 0xFFFF
     */
    fun jbdChecksum(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var sum = 0
        val end = (offset + length).coerceAtMost(data.size)
        for (i in offset until end) {
            sum += data[i].toInt() and 0xFF
        }
        return (0x10000 - sum) and 0xFFFF
    }

    /**
     * Daly BMS 8-bit additive checksum: sum(bytes) & 0xFF.
     */
    fun dalyChecksum(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var sum = 0
        val end = (offset + length).coerceAtMost(data.size)
        for (i in offset until end) {
            sum += data[i].toInt() and 0xFF
        }
        return sum and 0xFF
    }

    fun readUInt16BE(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }

    fun readInt16BE(data: ByteArray, offset: Int): Int {
        val raw = readUInt16BE(data, offset)
        return if (raw >= 0x8000) raw - 0x10000 else raw
    }

    fun readUInt16LE(data: ByteArray, offset: Int): Int {
        return (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
    }

    fun readInt16LE(data: ByteArray, offset: Int): Int {
        val raw = readUInt16LE(data, offset)
        return if (raw >= 0x8000) raw - 0x10000 else raw
    }

    fun readUInt32BE(data: ByteArray, offset: Int): Long {
        return ((data[offset].toLong() and 0xFFL) shl 24) or
            ((data[offset + 1].toLong() and 0xFFL) shl 16) or
            ((data[offset + 2].toLong() and 0xFFL) shl 8) or
            (data[offset + 3].toLong() and 0xFFL)
    }

    fun readUInt32LE(data: ByteArray, offset: Int): Long {
        return (data[offset].toLong() and 0xFFL) or
            ((data[offset + 1].toLong() and 0xFFL) shl 8) or
            ((data[offset + 2].toLong() and 0xFFL) shl 16) or
            ((data[offset + 3].toLong() and 0xFFL) shl 24)
    }

    fun ByteArray.toHexString(separator: String = " "): String =
        joinToString(separator) { "%02X".format(it.toInt() and 0xFF) }

    fun fromHexString(hex: String): ByteArray {
        val clean = hex.replace(Regex("[^0-9A-Fa-f]"), "")
        require(clean.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
