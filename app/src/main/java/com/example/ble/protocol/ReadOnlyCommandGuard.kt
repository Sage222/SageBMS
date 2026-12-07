package com.example.ble.protocol

/**
 * Enforces a hard read-only allowlist on every outgoing BLE TX command before it can be written
 * to any BMS characteristic. Guarantees SageBMS can NEVER modify BMS parameters, toggle MOSFETs,
 * reset cycle counters, or send configuration/write opcodes.
 */
object ReadOnlyCommandGuard {

    private val ALLOWED_TDT_READ_CMDS = setOf(
        TdtBmsProtocol.CMD_ANALOG,
        TdtBmsProtocol.CMD_WARNING,
        TdtBmsProtocol.CMD_VERSION,
        TdtBmsProtocol.CMD_MODEL
    )

    private val ALLOWED_JBD_READ_CMDS = setOf(
        JbdBmsProtocol.CMD_BASIC_INFO,
        JbdBmsProtocol.CMD_CELL_VOLTAGES,
        JbdBmsProtocol.CMD_DEVICE_NAME
    )

    private val ALLOWED_DALY_READ_CMDS = setOf(
        DalyBmsProtocol.CMD_SOC,
        DalyBmsProtocol.CMD_MOS_STATUS,
        DalyBmsProtocol.CMD_STATUS_INFO,
        DalyBmsProtocol.CMD_CELL_VOLTAGES,
        DalyBmsProtocol.CMD_TEMPERATURES,
        DalyBmsProtocol.CMD_CELL_BALANCE,
        DalyBmsProtocol.CMD_FAILURE_CODES
    )

    private val ALLOWED_BMC_READ_CMDS = setOf(
        HumsienkBmcProtocol.CMD_STATUS,
        HumsienkBmcProtocol.CMD_PACK_INFO,
        HumsienkBmcProtocol.CMD_CELL_VOLTAGES
    )

    /**
     * Returns true ONLY if [payload] is an exact, zero-data read-only telemetry query
     * for one of the supported BMS protocols. Any write/control frame returns false.
     */
    fun isAllowedReadOnlyQuery(payload: ByteArray): Boolean {
        if (payload.isEmpty()) return false

        // 1. TDT read-only query: 11 bytes, head 0x7E or 0x1E, ctrl 0x03, cmd in allowlist, len == 0, tail 0x0D
        if (payload.size == 11 &&
            (payload[0] == TdtBmsProtocol.HEAD_PRIMARY || payload[0] == TdtBmsProtocol.HEAD_ALTERNATE) &&
            payload[3] == 0x03.toByte() &&
            payload[5] in ALLOWED_TDT_READ_CMDS &&
            payload[6] == 0x00.toByte() &&
            payload[7] == 0x00.toByte() &&
            payload[10] == TdtBmsProtocol.TAIL
        ) {
            return true
        }

        // 2. JBD read-only query: 7 bytes, DD A5 <readCmd> 00 <crcH> <crcL> 77 (NEVER 0x5A write!)
        if (payload.size == 7 &&
            payload[0] == JbdBmsProtocol.HEAD &&
            payload[1] == 0xA5.toByte() &&
            payload[2] in ALLOWED_JBD_READ_CMDS &&
            payload[3] == 0x00.toByte() &&
            payload[6] == JbdBmsProtocol.TAIL
        ) {
            return true
        }

        // 3. Daly read-only query: 13 bytes, A5 40 <readCmd> 08 00..00 <sum>
        if (payload.size == DalyBmsProtocol.FRAME_LEN &&
            payload[0] == DalyBmsProtocol.HEAD &&
            payload[1] == DalyBmsProtocol.HOST_ADDR &&
            payload[2] in ALLOWED_DALY_READ_CMDS &&
            payload[3] == 0x08.toByte() &&
            (4..11).all { payload[it] == 0x00.toByte() }
        ) {
            return true
        }

        // 4. HumsiENK BMC read-only query: 5 bytes, AA <readCmd> 00 <sumLo> <sumHi>
        if (payload.size == 5 &&
            payload[0] == HumsienkBmcProtocol.HEAD &&
            payload[1] in ALLOWED_BMC_READ_CMDS &&
            payload[2] == 0x00.toByte()
        ) {
            return true
        }

        return false
    }
}
