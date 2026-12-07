package com.example.model

import kotlin.math.abs

enum class BmsProtocolType(val displayName: String, val shortLabel: String) {
    AUTO("Auto-Detect", "AUTO"),
    HUMSIENK_BMC("HumsiENK BMC (0xAA)", "BMC"),
    TDT("TDT / HumsiENK (0x7E)", "TDT"),
    JBD("JBD / Xiaoxiang", "JBD"),
    DALY("Daly Smart BMS", "DALY");

    companion object {
        fun fromStored(value: String?): BmsProtocolType =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: AUTO
    }
}

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    DISCOVERING,
    CONNECTED,
    ERROR
}

enum class BatteryChargeState {
    CHARGING,
    DISCHARGING,
    IDLE
}

enum class BankTopology(val label: String, val description: String) {
    PARALLEL("Parallel (1P / 4P)", "Sums current & capacity, averages pack voltage"),
    SERIES("Series (4S)", "Sums pack voltage, averages current & capacity");

    companion object {
        fun fromStored(value: String?): BankTopology =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: PARALLEL
    }
}

enum class PacketDirection {
    TX,
    RX,
    INFO,
    ERROR
}

data class BlePacketLogEntry(
    val timestampMs: Long,
    val direction: PacketDirection,
    val hex: String,
    val note: String
)

data class DiscoveredBleDevice(
    val macAddress: String,
    val name: String,
    val rssi: Int,
    val serviceUuids: List<String> = emptyList(),
    val manufacturerIds: List<Int> = emptyList(),
    val likelyBms: Boolean = false,
    val protocolHint: BmsProtocolType = BmsProtocolType.AUTO,
    val lastSeenMs: Long = System.currentTimeMillis()
)

data class BmsTelemetry(
    val timestampMs: Long = System.currentTimeMillis(),
    val protocolUsed: BmsProtocolType = BmsProtocolType.TDT,
    val packVoltage: Double? = null,
    val current: Double? = null,
    val socPercent: Double? = null,
    val sohPercent: Double? = null,
    val remainingCapacityAh: Double? = null,
    val fullCapacityAh: Double? = null,
    val designCapacityAh: Double? = null,
    val accumulatedCapacityAh: Double? = null,
    val cycles: Int? = null,
    val cellCount: Int = 0,
    val cellVoltages: List<Double> = emptyList(),
    val cellStates: List<Int> = emptyList(),
    val balancingCells: Set<Int> = emptySet(),
    val temperaturesC: List<Double> = emptyList(),
    val temperatureLabels: List<String> = emptyList(),
    val chargeMosfetOn: Boolean? = null,
    val dischargeMosfetOn: Boolean? = null,
    val heaterOn: Boolean? = null,
    val balancerActive: Boolean? = null,
    val operatingMode: String? = null,
    val problemCode: Long = 0L,
    val warningCode: Int = 0,
    val activeProtections: List<String> = emptyList(),
    val activeWarnings: List<String> = emptyList(),
    val remainingTimeMinutes: Int? = null,
    val sleepTimeMinutes: Int? = null,
    val balanceCurrentMa: Int? = null,
    val softwareVersion: String? = null,
    val hardwareVersion: String? = null,
    val deviceModel: String? = null,
    val productionDate: String? = null,
    val rawStatusHex: String? = null
) {
    val powerWatts: Double?
        get() {
            val v = packVoltage ?: return null
            val a = current ?: return null
            return v * a
        }

    val remainingEnergyWh: Double?
        get() {
            val v = packVoltage ?: return null
            val ah = remainingCapacityAh ?: return null
            return v * ah
        }

    val minCellVoltage: Double?
        get() = cellVoltages.minOrNull()

    val maxCellVoltage: Double?
        get() = cellVoltages.maxOrNull()

    val minCellIndex: Int?
        get() {
            val min = minCellVoltage ?: return null
            return cellVoltages.indexOfFirst { it == min }.takeIf { it >= 0 }?.plus(1)
        }

    val maxCellIndex: Int?
        get() {
            val max = maxCellVoltage ?: return null
            return cellVoltages.indexOfFirst { it == max }.takeIf { it >= 0 }?.plus(1)
        }

    val avgCellVoltage: Double?
        get() = if (cellVoltages.isNotEmpty()) cellVoltages.average() else null

    val cellDeltaMv: Int?
        get() {
            val min = minCellVoltage ?: return null
            val max = maxCellVoltage ?: return null
            return ((max - min) * 1000.0).toInt()
        }

    val minTempC: Double?
        get() = temperaturesC.minOrNull()

    val maxTempC: Double?
        get() = temperaturesC.maxOrNull()

    val chargeState: BatteryChargeState
        get() {
            val c = current ?: return BatteryChargeState.IDLE
            return when {
                c > 0.08 -> BatteryChargeState.CHARGING
                c < -0.08 -> BatteryChargeState.DISCHARGING
                else -> BatteryChargeState.IDLE
            }
        }

    val hasFault: Boolean
        get() = problemCode != 0L || activeProtections.isNotEmpty()

    val estimatedRuntimeMinutes: Int?
        get() {
            if (remainingTimeMinutes != null && remainingTimeMinutes > 0) return remainingTimeMinutes
            val c = current ?: return null
            val rem = remainingCapacityAh ?: return null
            if (abs(c) < 0.15) return null
            return if (c < 0) {
                ((rem / abs(c)) * 60.0).toInt().coerceAtLeast(0)
            } else {
                val cap = fullCapacityAh ?: designCapacityAh ?: return null
                val missing = (cap - rem).coerceAtLeast(0.0)
                ((missing / c) * 60.0).toInt().coerceAtLeast(0)
            }
        }
}

data class BatterySessionState(
    val macAddress: String,
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val activeProtocol: BmsProtocolType? = null,
    val tdtHeadByte: Byte? = null,
    val mtu: Int = 23,
    val discoveredServices: List<String> = emptyList(),
    val telemetry: BmsTelemetry? = null,
    val errorMessage: String? = null,
    val packetLogs: List<BlePacketLogEntry> = emptyList(),
    val pollCount: Int = 0,
    val lastPollSuccessMs: Long? = null
)

data class AppPreferences(
    val useFahrenheit: Boolean = false,
    val pollIntervalSeconds: Int = 5,
    val bankTopology: BankTopology = BankTopology.PARALLEL,
    val autoRecordTelemetry: Boolean = true
)
