package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.BluetoothSearching
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.ConnectionState
import com.example.model.DiscoveredBleDevice
import com.example.ui.BmsUiState
import com.example.ui.components.RenameBatteryDialog
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalTelemetryColors

@Composable
fun BleScannerScreen(
    state: BmsUiState,
    onRequestPermissions: () -> Unit,
    onRequestEnableBluetooth: () -> Unit,
    onStartScan: () -> Unit,
    onStopScan: () -> Unit,
    onToggleShowAll: (Boolean) -> Unit,
    onConnectAndSave: (DiscoveredBleDevice, String?) -> Unit,
    onSaveOnly: (DiscoveredBleDevice, String?) -> Unit,
    onDisconnect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val savedByMac = remember(state.savedBatteries) {
        state.savedBatteries.associateBy { it.macAddress }
    }
    val visibleDevices = remember(state.discoveredDevices, state.showAllBleDevices) {
        if (state.showAllBleDevices) {
            state.discoveredDevices
        } else {
            state.discoveredDevices.filter { it.likelyBms }
        }
    }

    var pendingAddDevice by remember { mutableStateOf<Pair<DiscoveredBleDevice, Boolean>?>(null) }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "scanner_header") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "BLE Device Scanner",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Discovers HumsiENK (HS*), TDT, JBD, and Daly LiFePO4 BMS broadcasts via real Bluetooth LE.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (state.isScanning) {
                            Button(
                                onClick = onStopScan,
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("stop_scan_button")
                            ) {
                                Icon(Icons.Filled.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.action_scan_stop))
                            }
                        } else {
                            Button(
                                onClick = onStartScan,
                                enabled = state.hasBlePermissions && state.isBluetoothEnabled,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("start_scan_button")
                            ) {
                                Icon(Icons.Filled.BluetoothSearching, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.action_scan_start))
                            }
                        }
                    }

                    if (state.isScanning) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, LocalTelemetryColors.current.cardStroke)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Show all BLE devices",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "${visibleDevices.size} shown · ${state.discoveredDevices.size} total nearby",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = state.showAllBleDevices,
                                onCheckedChange = onToggleShowAll,
                                modifier = Modifier.testTag("show_all_ble_switch")
                            )
                        }
                    }
                }
            }

            if (!state.hasBlePermissions || !state.isBluetoothEnabled) {
                item(key = "scan_ble_banner") {
                    BleReadinessBanner(
                        hasPermissions = state.hasBlePermissions,
                        isBluetoothEnabled = state.isBluetoothEnabled,
                        onRequestPermissions = onRequestPermissions,
                        onRequestEnableBluetooth = onRequestEnableBluetooth
                    )
                }
            }

            state.scanError?.let { err ->
                item(key = "scan_error") {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f)
                    ) {
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = LocalTelemetryColors.current.fault,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
            }

            if (visibleDevices.isEmpty()) {
                item(key = "empty_scan") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, LocalTelemetryColors.current.cardStroke)
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.BluetoothSearching,
                                contentDescription = stringResource(R.string.cd_bluetooth_icon),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(34.dp)
                            )
                            Text(
                                text = if (state.isScanning) {
                                    "Listening for BLE BMS broadcasts..."
                                } else {
                                    stringResource(R.string.empty_scan_title)
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (state.discoveredDevices.isNotEmpty() && !state.showAllBleDevices) {
                                    "${state.discoveredDevices.size} non-BMS BLE devices detected. Toggle \"Show all BLE devices\" if your battery uses a custom broadcast name."
                                } else {
                                    stringResource(R.string.empty_scan_subtitle)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(
                    items = visibleDevices,
                    key = { it.macAddress }
                ) { device ->
                    val saved = savedByMac[device.macAddress]
                    val sessionState = state.sessions[device.macAddress]?.connectionState ?: ConnectionState.DISCONNECTED
                    DiscoveredDeviceCard(
                        device = device,
                        savedCustomName = saved?.customName,
                        connectionState = sessionState,
                        onConnectClick = {
                            if (saved != null) {
                                onConnectAndSave(device, saved.customName)
                            } else {
                                pendingAddDevice = device to true
                            }
                        },
                        onSaveOnlyClick = {
                            pendingAddDevice = device to false
                        },
                        onDisconnectClick = { onDisconnect(device.macAddress) }
                    )
                }
            }

            item(key = "scanner_spacer") {
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }

    pendingAddDevice?.let { (device, connectImmediately) ->
        val suggested = savedByMac[device.macAddress]?.customName
            ?: "HumsiENK #${state.savedBatteries.size + 1}"
        RenameBatteryDialog(
            initialName = suggested,
            bleName = device.name,
            macAddress = device.macAddress,
            title = if (connectImmediately) "Name & Connect Battery" else "Save Battery",
            confirmLabel = if (connectImmediately) "Connect" else "Save",
            onDismiss = { pendingAddDevice = null },
            onConfirm = { customName ->
                if (connectImmediately) {
                    onConnectAndSave(device, customName)
                } else {
                    onSaveOnly(device, customName)
                }
                pendingAddDevice = null
            }
        )
    }
}

@Composable
private fun DiscoveredDeviceCard(
    device: DiscoveredBleDevice,
    savedCustomName: String?,
    connectionState: ConnectionState,
    onConnectClick: () -> Unit,
    onSaveOnlyClick: () -> Unit,
    onDisconnectClick: () -> Unit
) {
    val colors = LocalTelemetryColors.current
    val rssiColor = when {
        device.rssi >= -65 -> colors.charging
        device.rssi >= -82 -> colors.warning
        else -> colors.fault
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("scan_device_${device.macAddress}"),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (device.likelyBms) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f) else colors.cardStroke
        )
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = savedCustomName ?: device.name,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (device.likelyBms) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Text(
                                    text = device.protocolHint.shortLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = buildString {
                            if (savedCustomName != null) append("${device.name} · ")
                            append(device.macAddress)
                        },
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.SignalCellularAlt,
                        contentDescription = "Signal strength",
                        tint = rssiColor,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "${device.rssi} dBm",
                        fontFamily = JetBrainsMonoFontFamily,
                        fontWeight = FontWeight.Medium,
                        style = MaterialTheme.typography.bodySmall,
                        color = rssiColor
                    )
                }
            }

            if (device.serviceUuids.isNotEmpty()) {
                Text(
                    text = "Services: ${device.serviceUuids.joinToString(", ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (connectionState == ConnectionState.CONNECTED) {
                    OutlinedButton(
                        onClick = onDisconnectClick,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.action_disconnect))
                    }
                } else {
                    Button(
                        onClick = onConnectClick,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("scan_connect_${device.macAddress}")
                    ) {
                        Icon(Icons.Filled.BluetoothConnected, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (savedCustomName != null) "Connect" else "Name & Connect")
                    }
                }
                if (savedCustomName == null) {
                    FilledTonalButton(
                        onClick = onSaveOnlyClick,
                        modifier = Modifier.testTag("scan_save_${device.macAddress}")
                    ) {
                        Icon(Icons.Filled.BookmarkAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Save")
                    }
                }
            }
        }
    }
}
