package com.example.data.repository

import com.example.data.local.PreferencesRepository
import com.example.data.local.SavedBatteryDao
import com.example.data.local.SavedBatteryEntity
import com.example.data.local.TelemetrySampleDao
import com.example.data.local.TelemetrySampleEntity
import com.example.model.AppPreferences
import com.example.model.BankTopology
import com.example.model.BmsProtocolType
import com.example.model.BmsTelemetry
import kotlinx.coroutines.flow.Flow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BmsRepository(
    private val savedBatteryDao: SavedBatteryDao,
    private val telemetrySampleDao: TelemetrySampleDao,
    private val preferencesRepository: PreferencesRepository
) {
    val savedBatteries: Flow<List<SavedBatteryEntity>> = savedBatteryDao.observeAll()
    val preferences: Flow<AppPreferences> = preferencesRepository.preferencesFlow

    fun observeRecentSamples(macAddress: String, limit: Int = 180): Flow<List<TelemetrySampleEntity>> =
        telemetrySampleDao.observeRecentForBattery(macAddress, limit)

    fun observeSampleCount(macAddress: String): Flow<Int> =
        telemetrySampleDao.observeCountForBattery(macAddress)

    suspend fun ensureBatterySaved(
        macAddress: String,
        bleName: String,
        customName: String? = null,
        protocolHint: BmsProtocolType = BmsProtocolType.AUTO
    ): SavedBatteryEntity {
        val existing = savedBatteryDao.getByMac(macAddress)
        if (existing != null) {
            if (!customName.isNullOrBlank() && customName != existing.customName) {
                savedBatteryDao.updateCustomName(macAddress, customName.trim())
                return existing.copy(customName = customName.trim())
            }
            return existing
        }
        val cleanBle = bleName.ifBlank { "BMS ${macAddress.takeLast(5)}" }
        val entity = SavedBatteryEntity(
            macAddress = macAddress,
            customName = customName?.trim()?.takeIf { it.isNotEmpty() } ?: cleanBle,
            bleDeviceName = cleanBle,
            preferredProtocol = protocolHint.name
        )
        savedBatteryDao.upsert(entity)
        return entity
    }

    suspend fun renameBattery(macAddress: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isNotEmpty()) {
            savedBatteryDao.updateCustomName(macAddress, trimmed)
        }
    }

    suspend fun updatePreferredProtocol(macAddress: String, protocol: BmsProtocolType) {
        savedBatteryDao.updatePreferredProtocol(macAddress, protocol.name)
    }

    suspend fun updateCachedTdtHead(macAddress: String, headByte: Byte?) {
        savedBatteryDao.updateCachedTdtHead(macAddress, headByte?.toInt()?.and(0xFF))
    }

    suspend fun removeBattery(macAddress: String) {
        telemetrySampleDao.deleteForBattery(macAddress)
        savedBatteryDao.deleteByMac(macAddress)
    }

    suspend fun recordLiveTelemetry(macAddress: String, telemetry: BmsTelemetry, saveSample: Boolean) {
        savedBatteryDao.updateLastTelemetry(
            mac = macAddress,
            connectedAt = telemetry.timestampMs,
            soc = telemetry.socPercent,
            voltage = telemetry.packVoltage,
            designAh = telemetry.designCapacityAh ?: telemetry.fullCapacityAh,
            cellCount = telemetry.cellCount.takeIf { it > 0 }
        )
        if (saveSample) {
            val sample = TelemetrySampleEntity(
                macAddress = macAddress,
                timestampMs = telemetry.timestampMs,
                packVoltage = telemetry.packVoltage,
                current = telemetry.current,
                powerWatts = telemetry.powerWatts,
                socPercent = telemetry.socPercent,
                sohPercent = telemetry.sohPercent,
                remainingAh = telemetry.remainingCapacityAh,
                minCellMv = telemetry.minCellVoltage?.let { (it * 1000.0).toInt() },
                maxCellMv = telemetry.maxCellVoltage?.let { (it * 1000.0).toInt() },
                deltaMv = telemetry.cellDeltaMv,
                avgTempC = telemetry.temperaturesC.takeIf { it.isNotEmpty() }?.average(),
                problemCode = telemetry.problemCode,
                cellVoltagesCsv = telemetry.cellVoltages.joinToString(";") { "%.3f".format(Locale.US, it) }
            )
            telemetrySampleDao.insert(sample)
            telemetrySampleDao.pruneOldSamples(macAddress)
        }
    }

    suspend fun buildCsvExport(macAddress: String, batteryName: String): String {
        val samples = telemetrySampleDao.getAllForBattery(macAddress)
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("# CellPulse BMS Export - $batteryName ($macAddress)")
        sb.appendLine("timestamp,voltage_v,current_a,power_w,soc_pct,soh_pct,remaining_ah,min_cell_mv,max_cell_mv,delta_mv,avg_temp_c,problem_code,cell_voltages_v")
        for (s in samples) {
            sb.append(df.format(Date(s.timestampMs))).append(',')
            sb.append(s.packVoltage?.let { "%.2f".format(Locale.US, it) } ?: "").append(',')
            sb.append(s.current?.let { "%.2f".format(Locale.US, it) } ?: "").append(',')
            sb.append(s.powerWatts?.let { "%.1f".format(Locale.US, it) } ?: "").append(',')
            sb.append(s.socPercent?.let { "%.1f".format(Locale.US, it) } ?: "").append(',')
            sb.append(s.sohPercent?.let { "%.1f".format(Locale.US, it) } ?: "").append(',')
            sb.append(s.remainingAh?.let { "%.2f".format(Locale.US, it) } ?: "").append(',')
            sb.append(s.minCellMv ?: "").append(',')
            sb.append(s.maxCellMv ?: "").append(',')
            sb.append(s.deltaMv ?: "").append(',')
            sb.append(s.avgTempC?.let { "%.1f".format(Locale.US, it) } ?: "").append(',')
            sb.append("0x%X".format(s.problemCode)).append(',')
            sb.append('"').append(s.cellVoltagesCsv).append('"').appendLine()
        }
        return sb.toString()
    }

    suspend fun clearSamplesForBattery(macAddress: String) =
        telemetrySampleDao.deleteForBattery(macAddress)

    suspend fun clearAllSamples() = telemetrySampleDao.deleteAll()

    suspend fun setUseFahrenheit(enabled: Boolean) = preferencesRepository.setUseFahrenheit(enabled)
    suspend fun setPollIntervalSeconds(seconds: Int) = preferencesRepository.setPollIntervalSeconds(seconds)
    suspend fun setBankTopology(topology: BankTopology) = preferencesRepository.setBankTopology(topology)
    suspend fun setAutoRecordTelemetry(enabled: Boolean) = preferencesRepository.setAutoRecordTelemetry(enabled)
}
