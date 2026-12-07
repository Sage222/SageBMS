package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.local.SavedBatteryEntity
import com.example.data.local.TelemetrySampleEntity
import com.example.model.BatteryChargeState
import com.example.model.BatterySessionState
import com.example.model.BmsProtocolType
import com.example.model.BmsTelemetry
import com.example.model.ConnectionState
import com.example.model.PacketDirection
import com.example.ui.components.CellVoltageBarChart
import com.example.ui.components.ConnectionBadge
import com.example.ui.components.LiveSparklineChart
import com.example.ui.components.MetricTile
import com.example.ui.components.RenameBatteryDialog
import com.example.ui.components.SocRadialGauge
import com.example.ui.components.formatDurationMinutes
import com.example.ui.components.formatTemp
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalTelemetryColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

private enum class SparklineMetric(val label: String, val unit: String) {
    VOLTAGE("Voltage", "V"),
    CURRENT("Current", "A"),
    SOC("SoC", "%"),
    DELTA("Cell Δ", "mV")
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BatteryDetailScreen(
    battery: SavedBatteryEntity,
    session: BatterySessionState?,
    recentSamples: List<TelemetrySampleEntity>,
    totalSampleCount: Int,
    useFahrenheit: Boolean,
    onBack: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onPollNow: () -> Unit,
    onRename: (String) -> Unit,
    onProtocolOverride: (BmsProtocolType) -> Unit,
    onExportCsv: () -> Unit,
    onClearHistory: () -> Unit,
    onClearLogs: () -> Unit
) {
    BackHandler(onBack = onBack)

    val colors = LocalTelemetryColors.current
    val state = session?.connectionState ?: ConnectionState.DISCONNECTED
    val telemetry = session?.telemetry
    val isBusy = state == ConnectionState.CONNECTING || state == ConnectionState.DISCOVERING

    var showRenameDialog by remember { mutableStateOf(false) }
    var selectedMetric by remember { mutableStateOf(SparklineMetric.VOLTAGE) }
    var showDiagnostics by remember { mutableStateOf(state == ConnectionState.ERROR) }

    LaunchedEffect(state) {
        if (state == ConnectionState.ERROR) {
            showDiagnostics = true
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("detail_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back)
                        )
                    }
                },
                title = {
                    Column {
                        Text(
                            text = battery.customName,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${battery.bleDeviceName} · ${battery.macAddress}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = { showRenameDialog = true },
                        modifier = Modifier.testTag("detail_rename_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Edit,
                            contentDescription = stringResource(R.string.cd_rename_battery)
                        )
                    }
                    if (state == ConnectionState.CONNECTED) {
                        IconButton(
                            onClick = onPollNow,
                            modifier = Modifier.testTag("detail_poll_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = stringResource(R.string.cd_poll_battery)
                            )
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 760.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Connection Control Bar
                item(key = "connection_bar") {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, colors.cardStroke)
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        ConnectionBadge(state = state)
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.4f))
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Filled.Lock,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.secondary,
                                                    modifier = Modifier.size(11.dp)
                                                )
                                                Text(
                                                    text = "Read-Only",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.secondary
                                                )
                                            }
                                        }
                                    }
                                    val protoText = buildString {
                                        val p = session?.activeProtocol ?: BmsProtocolType.fromStored(battery.preferredProtocol)
                                        append(p.displayName)
                                        session?.tdtHeadByte?.let {
                                            append(" (0x%02X)".format(it.toInt() and 0xFF))
                                        }
                                        if (session != null && session.pollCount > 0) {
                                            append(" · ${session.pollCount} polls")
                                        }
                                    }
                                    Text(
                                        text = protoText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                if (state == ConnectionState.CONNECTED || isBusy) {
                                    OutlinedButton(
                                        onClick = onDisconnect,
                                        modifier = Modifier.testTag("detail_disconnect_button")
                                    ) {
                                        if (isBusy) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(15.dp),
                                                strokeWidth = 2.dp
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                        } else {
                                            Icon(Icons.Filled.LinkOff, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(modifier = Modifier.width(6.dp))
                                        }
                                        Text(stringResource(R.string.action_disconnect))
                                    }
                                } else {
                                    Button(
                                        onClick = onConnect,
                                        modifier = Modifier.testTag("detail_connect_button")
                                    ) {
                                        Icon(Icons.Filled.BluetoothConnected, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(stringResource(R.string.action_connect))
                                    }
                                }
                            }

                            session?.errorMessage?.let { err ->
                                Text(
                                    text = err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.fault
                                )
                            }
                        }
                    }
                }

                // Live Telemetry Sections (only shown when real BMS data has been received!)
                if (telemetry != null) {
                    item(key = "hero_gauge") {
                        HeroTelemetryCard(telemetry = telemetry)
                    }

                    item(key = "electrical_grid") {
                        ElectricalDetailsCard(telemetry = telemetry)
                    }

                    if (telemetry.cellVoltages.isNotEmpty()) {
                        item(key = "cell_voltages") {
                            CellVoltagesSection(telemetry = telemetry)
                        }
                    }

                    if (telemetry.temperaturesC.isNotEmpty()) {
                        item(key = "temperatures") {
                            TemperaturesSection(
                                telemetry = telemetry,
                                useFahrenheit = useFahrenheit
                            )
                        }
                    }

                    item(key = "status_and_protections") {
                        StatusAndProtectionsCard(telemetry = telemetry)
                    }
                } else {
                    item(key = "waiting_card") {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, colors.cardStroke)
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = when (state) {
                                        ConnectionState.CONNECTING -> "Establishing BLE link..."
                                        ConnectionState.DISCOVERING -> "Discovering BMS GATT characteristics & probing protocol..."
                                        ConnectionState.CONNECTED -> "Waiting for first BMS telemetry response..."
                                        else -> "Not Connected"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Connect to read live pack voltage, current, SoC, SoH, individual cell voltages, temperature sensors, MOSFETs, balancing state, and protection flags.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                // Captured History & CSV Export Card
                item(key = "history_card") {
                    CapturedHistoryCard(
                        recentSamples = recentSamples,
                        totalSampleCount = totalSampleCount,
                        selectedMetric = selectedMetric,
                        onSelectMetric = { selectedMetric = it },
                        onExportCsv = onExportCsv,
                        onClearHistory = onClearHistory
                    )
                }

                // Protocol Override & Raw BLE Packet Inspector
                item(key = "protocol_diagnostics") {
                    ProtocolInspectorCard(
                        battery = battery,
                        preferredProtocol = BmsProtocolType.fromStored(battery.preferredProtocol),
                        session = session,
                        expanded = showDiagnostics,
                        onToggleExpand = { showDiagnostics = !showDiagnostics },
                        onProtocolOverride = onProtocolOverride,
                        onClearLogs = onClearLogs
                    )
                }

                item(key = "detail_bottom_spacer") {
                    Spacer(modifier = Modifier.height(24.dp))
                }
            }
        }
    }

    if (showRenameDialog) {
        RenameBatteryDialog(
            initialName = battery.customName,
            bleName = battery.bleDeviceName,
            macAddress = battery.macAddress,
            onDismiss = { showRenameDialog = false },
            onConfirm = { newName ->
                onRename(newName)
                showRenameDialog = false
            }
        )
    }
}

@Composable
private fun HeroTelemetryCard(telemetry: BmsTelemetry) {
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
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SocRadialGauge(
                socPercent = telemetry.socPercent,
                packVoltage = telemetry.packVoltage,
                current = telemetry.current,
                powerWatts = telemetry.powerWatts,
                chargeState = telemetry.chargeState,
                hasFault = telemetry.hasFault
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricTile(
                    label = "Remaining",
                    value = telemetry.remainingCapacityAh?.let { "%.2f Ah".format(Locale.US, it) } ?: "--",
                    subtitle = telemetry.remainingEnergyWh?.let { "%.0f Wh".format(Locale.US, it) },
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "Runtime / ETA",
                    value = telemetry.estimatedRuntimeMinutes?.let { formatDurationMinutes(it) } ?: "Idle",
                    subtitle = when (telemetry.chargeState) {
                        BatteryChargeState.CHARGING -> "To full"
                        BatteryChargeState.DISCHARGING -> "Remaining"
                        BatteryChargeState.IDLE -> "Standby"
                    },
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "Cell Δ",
                    value = telemetry.cellDeltaMv?.let { "$it mV" } ?: "--",
                    valueColor = when {
                        (telemetry.cellDeltaMv ?: 0) >= 80 -> colors.fault
                        (telemetry.cellDeltaMv ?: 0) >= 35 -> colors.warning
                        else -> colors.charging
                    },
                    subtitle = if (telemetry.cellCount > 0) "${telemetry.cellCount}S Pack" else null,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun ElectricalDetailsCard(telemetry: BmsTelemetry) {
    val colors = LocalTelemetryColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardStroke)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Pack Specifications & Health",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricTile(
                    label = "Full Capacity",
                    value = telemetry.fullCapacityAh?.let { "%.1f Ah".format(Locale.US, it) } ?: "--",
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "Design Cap",
                    value = telemetry.designCapacityAh?.let { "%.1f Ah".format(Locale.US, it) } ?: "--",
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "Cycles",
                    value = telemetry.cycles?.toString() ?: "--",
                    modifier = Modifier.weight(1f)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricTile(
                    label = "SoH",
                    value = telemetry.sohPercent?.let { "%.0f%%".format(Locale.US, it) } ?: "--",
                    valueColor = colors.charging,
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "Min Cell",
                    value = telemetry.minCellVoltage?.let { "%.3f V".format(Locale.US, it) } ?: "--",
                    subtitle = telemetry.minCellIndex?.let { "Cell #$it" },
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "Max Cell",
                    value = telemetry.maxCellVoltage?.let { "%.3f V".format(Locale.US, it) } ?: "--",
                    subtitle = telemetry.maxCellIndex?.let { "Cell #$it" },
                    modifier = Modifier.weight(1f)
                )
            }

            val metaItems = buildList {
                telemetry.deviceModel?.let { add("Model: $it") }
                telemetry.softwareVersion?.let { add("FW: $it") }
                telemetry.productionDate?.let { add("Mfg: $it") }
                telemetry.accumulatedCapacityAh?.let { add("Accum: %.1f Ah".format(Locale.US, it)) }
                telemetry.sleepTimeMinutes?.let { add("Sleep: ${it}m") }
            }
            if (metaItems.isNotEmpty()) {
                Text(
                    text = metaItems.joinToString("  ·  "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun CellVoltagesSection(telemetry: BmsTelemetry) {
    val colors = LocalTelemetryColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardStroke)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Individual Cells (${telemetry.cellVoltages.size}S)",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                telemetry.cellDeltaMv?.let { delta ->
                    Text(
                        text = "Spread: $delta mV",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (delta >= 35) colors.warning else colors.charging
                    )
                }
            }

            CellVoltageBarChart(
                cellVoltages = telemetry.cellVoltages,
                balancingCells = telemetry.balancingCells
            )

            // 2-column grid of exact cell voltages
            val minV = telemetry.minCellVoltage
            val maxV = telemetry.maxCellVoltage
            val showMinMax = minV != null && maxV != null && (maxV - minV) >= 0.004

            val rows = telemetry.cellVoltages.chunked(2)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                rows.forEachIndexed { rowIdx, pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        pair.forEachIndexed { colIdx, voltage ->
                            val cellIndex = rowIdx * 2 + colIdx + 1
                            val isBalancing = cellIndex in telemetry.balancingCells
                            val isMin = showMinMax && voltage == minV
                            val isMax = showMinMax && voltage == maxV
                            val cellState = telemetry.cellStates.getOrNull(cellIndex - 1) ?: 0
                            CellTile(
                                cellNumber = cellIndex,
                                voltage = voltage,
                                isMin = isMin,
                                isMax = isMax,
                                isBalancing = isBalancing,
                                hasStateFault = cellState != 0,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (pair.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CellTile(
    cellNumber: Int,
    voltage: Double,
    isMin: Boolean,
    isMax: Boolean,
    isBalancing: Boolean,
    hasStateFault: Boolean,
    modifier: Modifier = Modifier
) {
    val colors = LocalTelemetryColors.current
    val highlight = when {
        hasStateFault -> colors.fault
        isBalancing -> colors.balancing
        isMax -> colors.warning
        isMin -> colors.idle
        else -> colors.charging
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        border = BorderStroke(
            width = 1.dp,
            color = if (isBalancing || hasStateFault || isMax || isMin) highlight.copy(alpha = 0.55f) else colors.cardStroke
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Cell %02d".format(cellNumber),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val tag = buildList {
                    if (isBalancing) add("BAL")
                    if (isMax) add("MAX")
                    if (isMin) add("MIN")
                    if (hasStateFault) add("ALM")
                }.joinToString("·")
                if (tag.isNotEmpty()) {
                    Text(
                        text = tag,
                        style = MaterialTheme.typography.labelSmall,
                        color = highlight,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Text(
                text = "%.3f V".format(Locale.US, voltage),
                fontFamily = JetBrainsMonoFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun TemperaturesSection(
    telemetry: BmsTelemetry,
    useFahrenheit: Boolean
) {
    val colors = LocalTelemetryColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardStroke)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Thermostat,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(19.dp)
                )
                Text(
                    text = "Temperature Sensors (${telemetry.temperaturesC.size})",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            val rows = telemetry.temperaturesC.indices.toList().chunked(2)
            rows.forEach { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    pair.forEach { idx ->
                        val tempC = telemetry.temperaturesC[idx]
                        val label = telemetry.temperatureLabels.getOrNull(idx) ?: "Sensor ${idx + 1}"
                        val tempColor = when {
                            tempC >= 55.0 || tempC <= 0.0 -> colors.fault
                            tempC >= 42.0 || tempC <= 5.0 -> colors.warning
                            else -> MaterialTheme.colorScheme.onSurface
                        }
                        MetricTile(
                            label = label,
                            value = formatTemp(tempC, useFahrenheit),
                            valueColor = tempColor,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun StatusAndProtectionsCard(telemetry: BmsTelemetry) {
    val colors = LocalTelemetryColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (telemetry.hasFault) colors.fault.copy(alpha = 0.6f) else colors.cardStroke)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "MOSFETs, Balancing & Protections",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricTile(
                    label = "Charge MOS",
                    value = when (telemetry.chargeMosfetOn) {
                        true -> "ON"
                        false -> "OFF"
                        null -> "--"
                    },
                    valueColor = when (telemetry.chargeMosfetOn) {
                        true -> colors.charging
                        false -> colors.fault
                        null -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "Discharge MOS",
                    value = when (telemetry.dischargeMosfetOn) {
                        true -> "ON"
                        false -> "OFF"
                        null -> "--"
                    },
                    valueColor = when (telemetry.dischargeMosfetOn) {
                        true -> colors.charging
                        false -> colors.fault
                        null -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "Balancer",
                    value = when {
                        telemetry.balancingCells.isNotEmpty() -> "ACTIVE"
                        telemetry.balancerActive == false -> "IDLE"
                        else -> "--"
                    },
                    valueColor = if (telemetry.balancingCells.isNotEmpty()) colors.balancing else MaterialTheme.colorScheme.onSurfaceVariant,
                    subtitle = if (telemetry.balancingCells.isNotEmpty()) {
                        "C${telemetry.balancingCells.sorted().joinToString(",")}"
                    } else null,
                    modifier = Modifier.weight(1f)
                )
            }

            if (telemetry.operatingMode != null || telemetry.heaterOn != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    telemetry.operatingMode?.let { mode ->
                        MetricTile(label = "BMS Mode", value = mode, modifier = Modifier.weight(1f))
                    }
                    telemetry.heaterOn?.let { h ->
                        MetricTile(
                            label = "Heater",
                            value = if (h) "ACTIVE" else "OFF",
                            valueColor = if (h) colors.warning else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            HorizontalDivider(color = colors.cardStroke.copy(alpha = 0.6f))

            if (!telemetry.hasFault && telemetry.activeWarnings.isEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = colors.charging,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "No Active Protection Faults or Warnings",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.charging,
                        fontWeight = FontWeight.Medium
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    telemetry.activeProtections.forEach { fault ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.WarningAmber,
                                contentDescription = null,
                                tint = colors.fault,
                                modifier = Modifier.size(17.dp)
                            )
                            Text(
                                text = fault,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.fault,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    telemetry.activeWarnings.forEach { warn ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.WarningAmber,
                                contentDescription = null,
                                tint = colors.warning,
                                modifier = Modifier.size(17.dp)
                            )
                            Text(
                                text = warn,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.warning
                            )
                        }
                    }
                }
            }

            telemetry.rawStatusHex?.let { hex ->
                Text(
                    text = "Raw registers: $hex",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CapturedHistoryCard(
    recentSamples: List<TelemetrySampleEntity>,
    totalSampleCount: Int,
    selectedMetric: SparklineMetric,
    onSelectMetric: (SparklineMetric) -> Unit,
    onExportCsv: () -> Unit,
    onClearHistory: () -> Unit
) {
    val colors = LocalTelemetryColors.current
    val chronological = remember(recentSamples) { recentSamples.asReversed() }
    val series = remember(chronological, selectedMetric) {
        chronological.mapNotNull { s ->
            when (selectedMetric) {
                SparklineMetric.VOLTAGE -> s.packVoltage
                SparklineMetric.CURRENT -> s.current
                SparklineMetric.SOC -> s.socPercent
                SparklineMetric.DELTA -> s.deltaMv?.toDouble()
            }
        }
    }
    val lineColor: Color = when (selectedMetric) {
        SparklineMetric.VOLTAGE -> colors.idle
        SparklineMetric.CURRENT -> colors.discharging
        SparklineMetric.SOC -> colors.charging
        SparklineMetric.DELTA -> colors.warning
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardStroke)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "Captured Telemetry History",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "$totalSampleCount real readings saved locally",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row {
                    IconButton(
                        onClick = onExportCsv,
                        enabled = totalSampleCount > 0,
                        modifier = Modifier.testTag("export_csv_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.IosShare,
                            contentDescription = stringResource(R.string.cd_export_csv)
                        )
                    }
                    IconButton(
                        onClick = onClearHistory,
                        enabled = totalSampleCount > 0,
                        modifier = Modifier.testTag("clear_history_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DeleteSweep,
                            contentDescription = "Clear history"
                        )
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                SparklineMetric.entries.forEach { metric ->
                    FilterChip(
                        selected = metric == selectedMetric,
                        onClick = { onSelectMetric(metric) },
                        label = { Text(metric.label) }
                    )
                }
            }

            LiveSparklineChart(
                values = series,
                lineColor = lineColor,
                unitSuffix = selectedMetric.unit
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProtocolInspectorCard(
    battery: SavedBatteryEntity,
    preferredProtocol: BmsProtocolType,
    session: BatterySessionState?,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onProtocolOverride: (BmsProtocolType) -> Unit,
    onClearLogs: () -> Unit
) {
    val colors = LocalTelemetryColors.current
    val context = LocalContext.current
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }
    var copiedReport by remember { mutableStateOf(false) }

    LaunchedEffect(copiedReport) {
        if (copiedReport) {
            kotlinx.coroutines.delay(2200L)
            copiedReport = false
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardStroke)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpand)
                    .testTag("protocol_inspector_toggle"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Terminal,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(19.dp)
                    )
                    Text(
                        text = "Protocol & BLE Diagnostics",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) "Collapse" else "Expand"
                )
            }

            if (expanded) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Protocol Selection",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    BmsProtocolType.entries.forEach { proto ->
                        FilterChip(
                            selected = proto == preferredProtocol,
                            onClick = { onProtocolOverride(proto) },
                            label = { Text(proto.displayName) },
                            modifier = Modifier.testTag("protocol_chip_${proto.name}")
                        )
                    }
                }

                if (session != null && session.discoveredServices.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "MTU: ${session.mtu} · Discovered GATT Services",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    session.discoveredServices.forEach { svc ->
                        Text(
                            text = svc,
                            fontFamily = JetBrainsMonoFontFamily,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Live BLE Packet Log (${session?.packetLogs?.size ?: 0})",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            onClick = {
                                val report = buildDiagnosticReport(battery, preferredProtocol, session, timeFmt)
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                clipboard?.setPrimaryClip(ClipData.newPlainText("SageBMS Diagnostics", report))
                                copiedReport = true
                            },
                            modifier = Modifier.testTag("copy_diagnostics_button")
                        ) {
                            Icon(
                                imageVector = if (copiedReport) Icons.Filled.Check else Icons.Filled.ContentCopy,
                                contentDescription = "Copy diagnostic report",
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (copiedReport) "Copied" else "Copy Report")
                        }
                        if (!session?.packetLogs.isNullOrEmpty()) {
                            TextButton(onClick = onClearLogs) {
                                Text("Clear")
                            }
                        }
                    }
                }

                val logs = session?.packetLogs.orEmpty().asReversed().take(30)
                if (logs.isEmpty()) {
                    Text(
                        text = "Connect to inspect live TX/RX hex frames.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            logs.forEach { entry ->
                                val dirColor = when (entry.direction) {
                                    PacketDirection.TX -> colors.idle
                                    PacketDirection.RX -> colors.charging
                                    PacketDirection.ERROR -> colors.fault
                                    PacketDirection.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
                                }
                                Text(
                                    text = buildString {
                                        append(timeFmt.format(Date(entry.timestampMs)))
                                        append(" [${entry.direction.name}] ")
                                        if (entry.note.isNotEmpty()) append("${entry.note} ")
                                        if (entry.hex.isNotEmpty()) append(entry.hex)
                                    },
                                    fontFamily = JetBrainsMonoFontFamily,
                                    fontSize = 10.sp,
                                    lineHeight = 14.sp,
                                    color = dirColor
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun buildDiagnosticReport(
    battery: SavedBatteryEntity,
    preferredProtocol: BmsProtocolType,
    session: BatterySessionState?,
    timeFmt: SimpleDateFormat
): String = buildString {
    appendLine("=== SageBMS Diagnostic Report (Read-Only) ===")
    appendLine("Battery: ${battery.customName} (BLE: ${battery.bleDeviceName})")
    appendLine("MAC: ${battery.macAddress}")
    appendLine("Preferred Protocol: ${preferredProtocol.displayName}")
    appendLine("Active Protocol: ${session?.activeProtocol?.displayName ?: "None"}")
    session?.tdtHeadByte?.let { appendLine("TDT Head: 0x%02X".format(it.toInt() and 0xFF)) }
    appendLine("State: ${session?.connectionState ?: ConnectionState.DISCONNECTED} | MTU: ${session?.mtu ?: 23} | Polls: ${session?.pollCount ?: 0}")
    session?.errorMessage?.let { appendLine("Error: $it") }
    appendLine()
    appendLine("--- Discovered GATT Services ---")
    val services = session?.discoveredServices.orEmpty()
    if (services.isEmpty()) {
        appendLine("(none)")
    } else {
        services.forEach { appendLine(it) }
    }
    session?.telemetry?.let { t ->
        appendLine()
        appendLine("--- Decoded Telemetry ---")
        appendLine("Pack V: ${t.packVoltage?.let { "%.3f V".format(Locale.US, it) } ?: "--"} | Current: ${t.current?.let { "%+.2f A".format(Locale.US, it) } ?: "--"} | Power: ${t.powerWatts?.let { "%.1f W".format(Locale.US, it) } ?: "--"}")
        appendLine("SoC: ${t.socPercent?.let { "%.1f%%".format(Locale.US, it) } ?: "--"} | SoH: ${t.sohPercent?.let { "%.1f%%".format(Locale.US, it) } ?: "--"} | Cycles: ${t.cycles ?: "--"}")
        appendLine("Rem/Full/Design Ah: ${t.remainingCapacityAh ?: "--"} / ${t.fullCapacityAh ?: "--"} / ${t.designCapacityAh ?: "--"}")
        if (t.cellVoltages.isNotEmpty()) {
            appendLine("Cells (${t.cellVoltages.size}S): ${t.cellVoltages.joinToString(", ") { "%.3fV".format(Locale.US, it) }}")
        }
        if (t.temperaturesC.isNotEmpty()) {
            appendLine("Temps: ${t.temperaturesC.joinToString(", ") { "%.1fC".format(Locale.US, it) }}")
        }
        appendLine("MOSFETs: CHG=${t.chargeMosfetOn} DSG=${t.dischargeMosfetOn} | Bal=${t.balancingCells} | Raw=${t.rawStatusHex ?: "--"}")
    }
    appendLine()
    appendLine("--- Raw BLE Packet Log ---")
    val logs = session?.packetLogs.orEmpty()
    if (logs.isEmpty()) {
        appendLine("(empty)")
    } else {
        logs.forEach { entry ->
            append(timeFmt.format(Date(entry.timestampMs)))
            append(" [${entry.direction.name}] ")
            if (entry.note.isNotEmpty()) append("${entry.note} ")
            if (entry.hex.isNotEmpty()) append(entry.hex)
            appendLine()
        }
    }
}

