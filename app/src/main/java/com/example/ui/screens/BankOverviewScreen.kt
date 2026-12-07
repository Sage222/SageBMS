package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.BluetoothDisabled
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.local.SavedBatteryEntity
import com.example.model.BankTopology
import com.example.model.BatteryChargeState
import com.example.model.BatterySessionState
import com.example.model.BmsProtocolType
import com.example.model.ConnectionState
import com.example.ui.BankSummary
import com.example.ui.BmsUiState
import com.example.ui.components.ConnectionBadge
import com.example.ui.components.MetricTile
import com.example.ui.components.RenameBatteryDialog
import com.example.ui.components.formatTemp
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalTelemetryColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

@Composable
fun BankOverviewScreen(
    state: BmsUiState,
    onRequestPermissions: () -> Unit,
    onRequestEnableBluetooth: () -> Unit,
    onOpenScanner: () -> Unit,
    onConnectBattery: (SavedBatteryEntity) -> Unit,
    onDisconnectBattery: (String) -> Unit,
    onConnectAll: () -> Unit,
    onDisconnectAll: () -> Unit,
    onOpenBatteryDetail: (String) -> Unit,
    onRenameBattery: (String, String) -> Unit,
    onRemoveBattery: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var renamingTarget by remember { mutableStateOf<SavedBatteryEntity?>(null) }
    var deletingTarget by remember { mutableStateOf<SavedBatteryEntity?>(null) }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "header") {
                BankHeaderRow(
                    connectedCount = state.bankSummary?.connectedCount ?: 0,
                    savedCount = state.savedBatteries.size,
                    onConnectAll = onConnectAll,
                    onDisconnectAll = onDisconnectAll
                )
            }

            if (!state.hasBlePermissions || !state.isBluetoothEnabled) {
                item(key = "ble_banner") {
                    BleReadinessBanner(
                        hasPermissions = state.hasBlePermissions,
                        isBluetoothEnabled = state.isBluetoothEnabled,
                        onRequestPermissions = onRequestPermissions,
                        onRequestEnableBluetooth = onRequestEnableBluetooth
                    )
                }
            }

            if (state.savedBatteries.isEmpty()) {
                item(key = "empty_bank") {
                    EmptyBankStateCard(onOpenScanner = onOpenScanner)
                }
            } else {
                state.bankSummary?.let { summary ->
                    if (summary.bankVoltage != null || summary.connectedCount > 0) {
                        item(key = "bank_summary") {
                            BankSummaryCard(
                                summary = summary,
                                topology = state.preferences.bankTopology
                            )
                        }
                    }
                }

                items(
                    items = state.savedBatteries,
                    key = { it.macAddress }
                ) { battery ->
                    val session = state.sessions[battery.macAddress]
                    BatteryBankCard(
                        battery = battery,
                        session = session,
                        useFahrenheit = state.preferences.useFahrenheit,
                        onClick = { onOpenBatteryDetail(battery.macAddress) },
                        onConnect = { onConnectBattery(battery) },
                        onDisconnect = { onDisconnectBattery(battery.macAddress) },
                        onRenameClick = { renamingTarget = battery },
                        onDeleteClick = { deletingTarget = battery }
                    )
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(76.dp))
            }
        }
    }

    renamingTarget?.let { target ->
        RenameBatteryDialog(
            initialName = target.customName,
            bleName = target.bleDeviceName,
            macAddress = target.macAddress,
            onDismiss = { renamingTarget = null },
            onConfirm = { newName ->
                onRenameBattery(target.macAddress, newName)
                renamingTarget = null
            }
        )
    }

    deletingTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingTarget = null },
            title = { Text("Remove Battery") },
            text = {
                Text(
                    "Remove \"${target.customName}\" (${target.macAddress}) and its captured local telemetry history?"
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onRemoveBattery(target.macAddress)
                        deletingTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.testTag("confirm_remove_battery_button")
                ) {
                    Text("Remove")
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingTarget = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun BankHeaderRow(
    connectedCount: Int,
    savedCount: Int,
    onConnectAll: () -> Unit,
    onDisconnectAll: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = if (savedCount == 0) {
                        "HumsiENK & BMS_BLE-HA Monitor"
                    } else {
                        "$connectedCount of $savedCount BMS connected"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (savedCount > 0) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = onConnectAll,
                    enabled = connectedCount < savedCount,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("connect_all_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Link,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.action_connect_all))
                }
                OutlinedButton(
                    onClick = onDisconnectAll,
                    enabled = connectedCount > 0,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("disconnect_all_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.LinkOff,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.action_disconnect_all))
                }
            }
        }
    }
}

@Composable
fun BleReadinessBanner(
    hasPermissions: Boolean,
    isBluetoothEnabled: Boolean,
    onRequestPermissions: () -> Unit,
    onRequestEnableBluetooth: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalTelemetryColors.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, colors.warning.copy(alpha = 0.55f))
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = if (!isBluetoothEnabled) Icons.Filled.BluetoothDisabled else Icons.Filled.Bluetooth,
                    contentDescription = stringResource(R.string.cd_bluetooth_icon),
                    tint = colors.warning
                )
                Text(
                    text = if (!hasPermissions) {
                        "Bluetooth Permissions Required"
                    } else {
                        "Bluetooth Is Turned Off"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = if (!hasPermissions) {
                    "Grant Nearby Devices (BLE Scan & Connect) permission so CellPulse can discover and communicate directly with your LiFePO4 batteries."
                } else {
                    "Turn on Bluetooth to scan for HumsiENK batteries and stream live BMS telemetry."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!hasPermissions) {
                Button(
                    onClick = onRequestPermissions,
                    modifier = Modifier.testTag("grant_ble_permissions_button")
                ) {
                    Text(stringResource(R.string.action_grant_permissions))
                }
            } else if (!isBluetoothEnabled) {
                Button(
                    onClick = onRequestEnableBluetooth,
                    modifier = Modifier.testTag("enable_bluetooth_button")
                ) {
                    Text(stringResource(R.string.action_enable_bluetooth))
                }
            }
        }
    }
}

@Composable
private fun EmptyBankStateCard(onOpenScanner: () -> Unit) {
    val colors = LocalTelemetryColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardStroke)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                            MaterialTheme.colorScheme.surface
                        )
                    )
                )
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Icon(
                    imageVector = Icons.Filled.BatteryChargingFull,
                    contentDescription = stringResource(R.string.cd_battery_icon),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .padding(14.dp)
                        .size(36.dp)
                )
            }
            Text(
                text = stringResource(R.string.empty_bank_title),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(R.string.empty_bank_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(4.dp))
            Button(
                onClick = onOpenScanner,
                modifier = Modifier.testTag("empty_scan_cta_button")
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Scan & Add Batteries")
            }
        }
    }
}

@Composable
private fun BankSummaryCard(
    summary: BankSummary,
    topology: BankTopology
) {
    val colors = LocalTelemetryColors.current
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("bank_summary_card"),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(
                        listOf(
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f),
                            MaterialTheme.colorScheme.surface
                        )
                    )
                )
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Bolt,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "Live Bank Totals",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Text(
                    text = topology.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (summary.bankVoltage == null) {
                Text(
                    text = "Connected to ${summary.connectedCount} BMS — waiting for first telemetry frame...",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MetricTile(
                        label = "Avg SoC",
                        value = summary.averageSoc?.let { "%.1f%%".format(Locale.US, it) } ?: "--",
                        valueColor = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        label = if (topology == BankTopology.SERIES) "Bank V" else "Avg V",
                        value = "%.2f V".format(Locale.US, summary.bankVoltage),
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        label = if (topology == BankTopology.SERIES) "Avg A" else "Total A",
                        value = summary.totalCurrent?.let {
                            val sign = if (it > 0.05) "+" else ""
                            "$sign%.1f A".format(Locale.US, it)
                        } ?: "--",
                        valueColor = when {
                            (summary.totalCurrent ?: 0.0) > 0.08 -> colors.charging
                            (summary.totalCurrent ?: 0.0) < -0.08 -> colors.discharging
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MetricTile(
                        label = "Total Power",
                        value = summary.totalPowerWatts?.let { "%.0f W".format(Locale.US, abs(it)) } ?: "--",
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        label = "Remaining",
                        value = summary.totalRemainingAh?.let { "%.1f Ah".format(Locale.US, it) } ?: "--",
                        subtitle = summary.totalDesignAh?.let { "of %.0f Ah".format(Locale.US, it) },
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        label = "Max Δ Cell",
                        value = summary.maxDeltaMv?.let { "$it mV" } ?: "--",
                        valueColor = when {
                            (summary.maxDeltaMv ?: 0) >= 80 -> colors.fault
                            (summary.maxDeltaMv ?: 0) >= 35 -> colors.warning
                            else -> colors.charging
                        },
                        modifier = Modifier.weight(1f)
                    )
                }

                if (summary.activeFaultCount > 0) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.WarningAmber,
                            contentDescription = null,
                            tint = colors.fault,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "${summary.activeFaultCount} battery reporting active protection fault",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.fault
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BatteryBankCard(
    battery: SavedBatteryEntity,
    session: BatterySessionState?,
    useFahrenheit: Boolean,
    onClick: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onRenameClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val colors = LocalTelemetryColors.current
    val state = session?.connectionState ?: ConnectionState.DISCONNECTED
    val telemetry = session?.telemetry
    val isLive = state == ConnectionState.CONNECTED && telemetry != null
    val isBusy = state == ConnectionState.CONNECTING || state == ConnectionState.DISCOVERING

    val borderColor = when {
        telemetry?.hasFault == true -> colors.fault.copy(alpha = 0.7f)
        state == ConnectionState.CONNECTED -> colors.charging.copy(alpha = 0.45f)
        state == ConnectionState.ERROR -> colors.fault.copy(alpha = 0.5f)
        else -> colors.cardStroke
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .testTag("battery_card_${battery.macAddress}"),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Top identity + actions row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = battery.customName,
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        val protoLabel = (session?.activeProtocol ?: BmsProtocolType.fromStored(battery.preferredProtocol)).shortLabel
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Text(
                                text = protoLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        text = "${battery.bleDeviceName} · ${battery.macAddress}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onRenameClick,
                        modifier = Modifier.testTag("rename_button_${battery.macAddress}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Edit,
                            contentDescription = stringResource(R.string.cd_rename_battery),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    IconButton(
                        onClick = onDeleteClick,
                        modifier = Modifier.testTag("delete_button_${battery.macAddress}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DeleteOutline,
                            contentDescription = stringResource(R.string.action_remove),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
            }

            // Connection status + individual Connect / Disconnect button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                ConnectionBadge(state = state)

                if (state == ConnectionState.CONNECTED || isBusy) {
                    OutlinedButton(
                        onClick = onDisconnect,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("disconnect_btn_${battery.macAddress}")
                    ) {
                        if (isBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                        } else {
                            Icon(
                                imageVector = Icons.Filled.LinkOff,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        Text(stringResource(R.string.action_disconnect))
                    }
                } else {
                    Button(
                        onClick = onConnect,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("connect_btn_${battery.macAddress}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.BluetoothConnected,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.action_connect))
                    }
                }
            }

            if (isLive && telemetry != null) {
                // Live SoC progress bar + headline figures
                val soc = (telemetry.socPercent ?: 0.0).toFloat().coerceIn(0f, 100f)
                val accent = when {
                    telemetry.hasFault -> colors.fault
                    telemetry.chargeState == BatteryChargeState.CHARGING -> colors.charging
                    telemetry.chargeState == BatteryChargeState.DISCHARGING -> colors.discharging
                    else -> colors.idle
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom
                    ) {
                        Text(
                            text = telemetry.socPercent?.let { "%.0f%% SoC".format(Locale.US, it) } ?: "--% SoC",
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 20.sp,
                            color = accent
                        )
                        Text(
                            text = telemetry.remainingCapacityAh?.let { rem ->
                                val cap = telemetry.designCapacityAh ?: telemetry.fullCapacityAh
                                if (cap != null) "%.1f / %.0f Ah".format(Locale.US, rem, cap)
                                else "%.1f Ah".format(Locale.US, rem)
                            } ?: "",
                            fontFamily = JetBrainsMonoFontFamily,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    LinearProgressIndicator(
                        progress = { soc / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = accent,
                        trackColor = colors.gaugeTrack
                    )
                }

                // Telemetry metrics row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MetricTile(
                        label = "Voltage",
                        value = telemetry.packVoltage?.let { "%.2f V".format(Locale.US, it) } ?: "--",
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        label = "Current",
                        value = telemetry.current?.let {
                            val sign = if (it > 0.05) "+" else ""
                            "$sign%.2f A".format(Locale.US, it)
                        } ?: "--",
                        valueColor = accent,
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        label = "Δ Cell",
                        value = telemetry.cellDeltaMv?.let { "$it mV" } ?: "--",
                        valueColor = when {
                            (telemetry.cellDeltaMv ?: 0) >= 80 -> colors.fault
                            (telemetry.cellDeltaMv ?: 0) >= 35 -> colors.warning
                            else -> colors.charging
                        },
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        label = "Temp",
                        value = telemetry.maxTempC?.let { formatTemp(it, useFahrenheit) } ?: "--",
                        modifier = Modifier.weight(1f)
                    )
                }

                if (telemetry.hasFault || telemetry.balancingCells.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (telemetry.hasFault) {
                            Text(
                                text = "FAULT: ${telemetry.activeProtections.firstOrNull() ?: "0x%X".format(telemetry.problemCode)}",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.fault,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (telemetry.balancingCells.isNotEmpty()) {
                            Text(
                                text = "Balancing C${telemetry.balancingCells.sorted().joinToString(",")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.balancing
                            )
                        }
                    }
                }
            } else if (!session?.errorMessage.isNullOrBlank()) {
                Text(
                    text = session?.errorMessage.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.fault
                )
            } else {
                // Disconnected state — show real last-seen info only if previously polled
                val lastSeenText = if (battery.lastConnectedAtMs != null && battery.lastVoltage != null) {
                    val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
                    val socStr = battery.lastSoc?.let { "%.0f%%".format(Locale.US, it) } ?: "--%"
                    val vStr = "%.2fV".format(Locale.US, battery.lastVoltage)
                    "Last live reading (${fmt.format(Date(battery.lastConnectedAtMs))}): $socStr · $vStr"
                } else {
                    "Tap Connect to read live BMS data from this battery."
                }
                Text(
                    text = lastSeenText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
