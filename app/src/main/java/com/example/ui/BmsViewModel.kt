package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ble.BmsBleScanner
import com.example.ble.BmsConnectionManager
import com.example.data.local.BmsDatabase
import com.example.data.local.PreferencesRepository
import com.example.data.local.SavedBatteryEntity
import com.example.data.local.TelemetrySampleEntity
import com.example.data.repository.BmsRepository
import com.example.model.AppPreferences
import com.example.model.BankTopology
import com.example.model.BatterySessionState
import com.example.model.BmsProtocolType
import com.example.model.ConnectionState
import com.example.model.DiscoveredBleDevice
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class HomeTab {
    BANK,
    SCANNER,
    SETTINGS
}

data class BankSummary(
    val connectedCount: Int,
    val totalSavedCount: Int,
    val bankVoltage: Double?,
    val totalCurrent: Double?,
    val totalPowerWatts: Double?,
    val averageSoc: Double?,
    val totalRemainingAh: Double?,
    val totalDesignAh: Double?,
    val maxDeltaMv: Int?,
    val activeFaultCount: Int,
    val balancingCount: Int
)

data class BmsUiState(
    val savedBatteries: List<SavedBatteryEntity> = emptyList(),
    val sessions: Map<String, BatterySessionState> = emptyMap(),
    val discoveredDevices: List<DiscoveredBleDevice> = emptyList(),
    val isScanning: Boolean = false,
    val scanError: String? = null,
    val showAllBleDevices: Boolean = false,
    val preferences: AppPreferences = AppPreferences(),
    val hasBlePermissions: Boolean = false,
    val isBluetoothEnabled: Boolean = false,
    val selectedTab: HomeTab = HomeTab.BANK,
    val selectedBatteryMac: String? = null,
    val bankSummary: BankSummary? = null
)

class BmsViewModel(application: Application) : AndroidViewModel(application) {

    private val database = BmsDatabase.getInstance(application)
    private val preferencesRepo = PreferencesRepository(application)
    private val repository = BmsRepository(
        savedBatteryDao = database.savedBatteryDao(),
        telemetrySampleDao = database.telemetrySampleDao(),
        preferencesRepository = preferencesRepo
    )

    private val bleScanner = BmsBleScanner(application)

    private var currentAutoRecord = true

    private val connectionManager = BmsConnectionManager(
        context = application,
        onTelemetryCaptured = { mac, telemetry ->
            repository.recordLiveTelemetry(mac, telemetry, saveSample = currentAutoRecord)
        },
        onProtocolDetected = { mac, protocol, tdtHead ->
            repository.updateCachedTdtHead(mac, tdtHead)
        }
    )

    private val selectedTabFlow = MutableStateFlow(HomeTab.BANK)
    private val selectedBatteryMacFlow = MutableStateFlow<String?>(null)
    private val showAllBleFlow = MutableStateFlow(false)
    private val bleReadinessFlow = MutableStateFlow(
        bleScanner.hasRequiredScanPermissions() to bleScanner.isBluetoothEnabled()
    )

    init {
        viewModelScope.launch {
            repository.preferences.collect { prefs ->
                connectionManager.pollIntervalSeconds = prefs.pollIntervalSeconds
                currentAutoRecord = prefs.autoRecordTelemetry
            }
        }
    }

    private val navAndFilterFlow = combine(
        selectedTabFlow,
        selectedBatteryMacFlow,
        showAllBleFlow,
        bleReadinessFlow
    ) { tab, selectedMac, showAll, readiness ->
        NavState(tab, selectedMac, showAll, readiness.first, readiness.second)
    }

    private val scanStateFlow = combine(
        bleScanner.discoveredDevices,
        bleScanner.isScanning,
        bleScanner.scanError
    ) { devices, scanning, error ->
        ScanState(devices, scanning, error)
    }

    val uiState: StateFlow<BmsUiState> = combine(
        repository.savedBatteries,
        connectionManager.sessions,
        repository.preferences,
        scanStateFlow,
        navAndFilterFlow
    ) { saved, sessions, prefs, scan, nav ->
        val summary = computeBankSummary(saved, sessions, prefs.bankTopology)
        BmsUiState(
            savedBatteries = saved,
            sessions = sessions,
            discoveredDevices = scan.devices,
            isScanning = scan.isScanning,
            scanError = scan.scanError,
            showAllBleDevices = nav.showAllBle,
            preferences = prefs,
            hasBlePermissions = nav.hasPermissions,
            isBluetoothEnabled = nav.isBtEnabled,
            selectedTab = nav.tab,
            selectedBatteryMac = nav.selectedMac,
            bankSummary = summary
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = BmsUiState(
            hasBlePermissions = bleScanner.hasRequiredScanPermissions(),
            isBluetoothEnabled = bleScanner.isBluetoothEnabled()
        )
    )

    fun refreshBleStatus() {
        bleReadinessFlow.value = bleScanner.hasRequiredScanPermissions() to bleScanner.isBluetoothEnabled()
    }

    fun selectTab(tab: HomeTab) {
        selectedTabFlow.value = tab
        if (tab != HomeTab.SCANNER) {
            bleScanner.stopScan()
        }
    }

    fun openBatteryDetail(macAddress: String) {
        selectedBatteryMacFlow.value = macAddress
    }

    fun closeBatteryDetail() {
        selectedBatteryMacFlow.value = null
    }

    fun setShowAllBleDevices(showAll: Boolean) {
        showAllBleFlow.value = showAll
    }

    fun startScan() {
        refreshBleStatus()
        bleScanner.startScan()
    }

    fun stopScan() {
        bleScanner.stopScan()
    }

    fun connectDiscoveredDevice(
        device: DiscoveredBleDevice,
        customName: String? = null
    ) {
        val wasScanning = uiState.value.isScanning
        bleScanner.stopScan()
        viewModelScope.launch {
            val saved = repository.ensureBatterySaved(
                macAddress = device.macAddress,
                bleName = device.name,
                customName = customName,
                protocolHint = BmsProtocolType.AUTO
            )
            selectedTabFlow.value = HomeTab.BANK
            selectedBatteryMacFlow.value = saved.macAddress
            if (wasScanning) {
                // Give the Android BLE controller time to release scan resources before connectGatt()
                delay(300L)
            }
            connectionManager.connect(
                macAddress = saved.macAddress,
                preferredProtocol = BmsProtocolType.fromStored(saved.preferredProtocol),
                cachedTdtHead = saved.cachedTdtHead?.toByte()
            )
        }
    }

    fun saveDiscoveredDeviceOnly(device: DiscoveredBleDevice, customName: String?) {
        viewModelScope.launch {
            repository.ensureBatterySaved(
                macAddress = device.macAddress,
                bleName = device.name,
                customName = customName,
                protocolHint = BmsProtocolType.AUTO
            )
        }
    }

    fun connectBattery(battery: SavedBatteryEntity) {
        refreshBleStatus()
        val wasScanning = uiState.value.isScanning
        bleScanner.stopScan()
        viewModelScope.launch {
            if (wasScanning) {
                delay(250L)
            }
            connectionManager.connect(
                macAddress = battery.macAddress,
                preferredProtocol = BmsProtocolType.fromStored(battery.preferredProtocol),
                cachedTdtHead = battery.cachedTdtHead?.toByte()
            )
        }
    }

    fun disconnectBattery(macAddress: String) {
        connectionManager.disconnect(macAddress)
    }

    fun connectAllSaved() {
        refreshBleStatus()
        val list = uiState.value.savedBatteries
        if (list.isEmpty()) return
        val targets = list.map {
            Triple(
                it.macAddress,
                BmsProtocolType.fromStored(it.preferredProtocol),
                it.cachedTdtHead?.toByte()
            )
        }
        connectionManager.connectMultiple(targets)
    }

    fun disconnectAll() {
        connectionManager.disconnectAll()
    }

    fun pollNow(macAddress: String) {
        connectionManager.pollNow(macAddress)
    }

    fun renameBattery(macAddress: String, newName: String) {
        viewModelScope.launch {
            repository.renameBattery(macAddress, newName)
        }
    }

    fun setProtocolOverride(macAddress: String, protocol: BmsProtocolType) {
        viewModelScope.launch {
            repository.updatePreferredProtocol(macAddress, protocol)
            repository.updateCachedTdtHead(macAddress, null)
            val current = uiState.value.sessions[macAddress]?.connectionState
            if (current == ConnectionState.CONNECTED || current == ConnectionState.ERROR) {
                connectionManager.disconnect(macAddress)
                connectionManager.connect(macAddress, protocol, null)
            }
        }
    }

    fun removeBattery(macAddress: String) {
        connectionManager.disconnect(macAddress)
        if (selectedBatteryMacFlow.value == macAddress) {
            selectedBatteryMacFlow.value = null
        }
        viewModelScope.launch {
            repository.removeBattery(macAddress)
        }
    }

    fun observeRecentSamples(macAddress: String): Flow<List<TelemetrySampleEntity>> =
        repository.observeRecentSamples(macAddress)

    fun observeSampleCount(macAddress: String): Flow<Int> =
        repository.observeSampleCount(macAddress)

    fun exportCsv(macAddress: String, batteryName: String, onReady: (String) -> Unit) {
        viewModelScope.launch {
            val csv = repository.buildCsvExport(macAddress, batteryName)
            onReady(csv)
        }
    }

    fun clearSamples(macAddress: String) {
        viewModelScope.launch { repository.clearSamplesForBattery(macAddress) }
    }

    fun clearAllSamples() {
        viewModelScope.launch { repository.clearAllSamples() }
    }

    fun clearPacketLogs(macAddress: String) {
        connectionManager.clearLogs(macAddress)
    }

    fun setUseFahrenheit(enabled: Boolean) {
        viewModelScope.launch { repository.setUseFahrenheit(enabled) }
    }

    fun setPollIntervalSeconds(seconds: Int) {
        viewModelScope.launch { repository.setPollIntervalSeconds(seconds) }
    }

    fun setBankTopology(topology: BankTopology) {
        viewModelScope.launch { repository.setBankTopology(topology) }
    }

    fun setAutoRecordTelemetry(enabled: Boolean) {
        viewModelScope.launch { repository.setAutoRecordTelemetry(enabled) }
    }

    override fun onCleared() {
        bleScanner.stopScan()
        connectionManager.shutdown()
        super.onCleared()
    }

    private fun computeBankSummary(
        saved: List<SavedBatteryEntity>,
        sessions: Map<String, BatterySessionState>,
        topology: BankTopology
    ): BankSummary? {
        if (saved.isEmpty()) return null
        val connectedSessions = saved.mapNotNull { b ->
            sessions[b.macAddress]?.takeIf { it.connectionState == ConnectionState.CONNECTED }
        }
        val liveTelemetries = connectedSessions.mapNotNull { it.telemetry }
        if (liveTelemetries.isEmpty()) {
            return BankSummary(
                connectedCount = connectedSessions.size,
                totalSavedCount = saved.size,
                bankVoltage = null,
                totalCurrent = null,
                totalPowerWatts = null,
                averageSoc = null,
                totalRemainingAh = null,
                totalDesignAh = null,
                maxDeltaMv = null,
                activeFaultCount = 0,
                balancingCount = 0
            )
        }

        val voltages = liveTelemetries.mapNotNull { it.packVoltage }
        val currents = liveTelemetries.mapNotNull { it.current }
        val powers = liveTelemetries.mapNotNull { it.powerWatts }
        val socs = liveTelemetries.mapNotNull { it.socPercent }
        val remAhs = liveTelemetries.mapNotNull { it.remainingCapacityAh }
        val designAhs = liveTelemetries.mapNotNull { it.designCapacityAh ?: it.fullCapacityAh }
        val deltas = liveTelemetries.mapNotNull { it.cellDeltaMv }

        val bankVoltage = when {
            voltages.isEmpty() -> null
            topology == BankTopology.SERIES -> voltages.sum()
            else -> voltages.average()
        }
        val bankCurrent = when {
            currents.isEmpty() -> null
            topology == BankTopology.SERIES -> currents.average()
            else -> currents.sum()
        }
        val bankRemAh = when {
            remAhs.isEmpty() -> null
            topology == BankTopology.SERIES -> remAhs.minOrNull()
            else -> remAhs.sum()
        }
        val bankDesignAh = when {
            designAhs.isEmpty() -> null
            topology == BankTopology.SERIES -> designAhs.average()
            else -> designAhs.sum()
        }

        return BankSummary(
            connectedCount = connectedSessions.size,
            totalSavedCount = saved.size,
            bankVoltage = bankVoltage,
            totalCurrent = bankCurrent,
            totalPowerWatts = powers.takeIf { it.isNotEmpty() }?.sum(),
            averageSoc = socs.takeIf { it.isNotEmpty() }?.average(),
            totalRemainingAh = bankRemAh,
            totalDesignAh = bankDesignAh,
            maxDeltaMv = deltas.maxOrNull(),
            activeFaultCount = liveTelemetries.count { it.hasFault },
            balancingCount = liveTelemetries.count { it.balancingCells.isNotEmpty() }
        )
    }

    private data class NavState(
        val tab: HomeTab,
        val selectedMac: String?,
        val showAllBle: Boolean,
        val hasPermissions: Boolean,
        val isBtEnabled: Boolean
    )

    private data class ScanState(
        val devices: List<DiscoveredBleDevice>,
        val isScanning: Boolean,
        val scanError: String?
    )
}
