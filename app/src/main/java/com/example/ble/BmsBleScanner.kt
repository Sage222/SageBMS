package com.example.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.model.DiscoveredBleDevice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

class BmsBleScanner(private val context: Context) {

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<DiscoveredBleDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<DiscoveredBleDevice>> = _discoveredDevices.asStateFlow()

    private val _scanError = MutableStateFlow<String?>(null)
    val scanError: StateFlow<String?> = _scanError.asStateFlow()

    private val deviceMap = LinkedHashMap<String, DiscoveredBleDevice>()

    fun hasRequiredScanPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handleScanResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { handleScanResult(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            _isScanning.value = false
            _scanError.value = when (errorCode) {
                SCAN_FAILED_ALREADY_STARTED -> "BLE scan is already active."
                SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "BLE scanner registration failed. Try toggling Bluetooth."
                SCAN_FAILED_FEATURE_UNSUPPORTED -> "Bluetooth Low Energy scanning is unsupported on this device."
                SCAN_FAILED_INTERNAL_ERROR -> "Internal Bluetooth stack error (code $errorCode)."
                else -> "BLE scan failed (code $errorCode)."
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleScanResult(result: ScanResult) {
        val device = result.device ?: return
        val address = device.address ?: return
        val record = result.scanRecord

        val advName = record?.deviceName
        val devName = try {
            device.name
        } catch (_: SecurityException) {
            null
        }
        val resolvedName = advName?.takeIf { it.isNotBlank() }
            ?: devName?.takeIf { it.isNotBlank() }
            ?: deviceMap[address]?.name
            ?: "Unnamed BLE Device"

        val serviceUuids: List<UUID> = record?.serviceUuids?.map { it.uuid } ?: emptyList()
        val mfgIds = mutableListOf<Int>()
        record?.manufacturerSpecificData?.let { sparse ->
            for (i in 0 until sparse.size()) {
                mfgIds.add(sparse.keyAt(i))
            }
        }

        val (likelyBms, hint) = BmsGattUuids.classifyAdvertisedDevice(resolvedName, serviceUuids, mfgIds)
        val existing = deviceMap[address]
        val mergedUuids = (existing?.serviceUuids.orEmpty() + serviceUuids.map { BmsGattUuids.shortUuid(it) }).distinct()
        val mergedMfg = (existing?.manufacturerIds.orEmpty() + mfgIds).distinct()

        val entry = DiscoveredBleDevice(
            macAddress = address,
            name = resolvedName,
            rssi = result.rssi,
            serviceUuids = mergedUuids,
            manufacturerIds = mergedMfg,
            likelyBms = likelyBms || (existing?.likelyBms == true),
            protocolHint = if (hint.name != "AUTO") hint else (existing?.protocolHint ?: hint),
            lastSeenMs = System.currentTimeMillis()
        )
        synchronized(deviceMap) {
            deviceMap[address] = entry
            _discoveredDevices.value = deviceMap.values
                .sortedWith(compareByDescending<DiscoveredBleDevice> { it.likelyBms }.thenByDescending { it.rssi })
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        _scanError.value = null
        if (!hasRequiredScanPermissions()) {
            _scanError.value = "Bluetooth permissions are required to scan for BMS devices."
            return
        }
        val adapter = bluetoothAdapter
        if (adapter == null) {
            _scanError.value = "This device does not have a Bluetooth adapter."
            return
        }
        if (!adapter.isEnabled) {
            _scanError.value = "Bluetooth is turned off. Enable Bluetooth to scan."
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            _scanError.value = "Bluetooth LE scanner is unavailable."
            return
        }
        if (_isScanning.value) return

        synchronized(deviceMap) {
            deviceMap.clear()
            _discoveredDevices.value = emptyList()
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        try {
            scanner.startScan(null, settings, scanCallback)
            _isScanning.value = true
        } catch (se: SecurityException) {
            _scanError.value = "Missing Bluetooth permission: ${se.message}"
            _isScanning.value = false
        } catch (t: Throwable) {
            _scanError.value = "Unable to start BLE scan: ${t.message}"
            _isScanning.value = false
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (!_isScanning.value) return
        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Throwable) {
            // Ignore stop failures when adapter turned off
        } finally {
            _isScanning.update { false }
        }
    }
}
