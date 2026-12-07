package com.example.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.BatteryChargeState
import com.example.model.ConnectionState
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalTelemetryColors
import java.util.Locale
import kotlin.math.abs

fun formatTemp(celsius: Double, useFahrenheit: Boolean): String {
    return if (useFahrenheit) {
        val f = celsius * 9.0 / 5.0 + 32.0
        "%.1f°F".format(Locale.US, f)
    } else {
        "%.1f°C".format(Locale.US, celsius)
    }
}

fun formatDurationMinutes(minutes: Int): String {
    val hrs = minutes / 60
    val mins = minutes % 60
    return when {
        hrs >= 24 -> "${hrs / 24}d ${hrs % 24}h"
        hrs > 0 -> "${hrs}h ${mins}m"
        else -> "${mins}m"
    }
}

@Composable
fun ConnectionBadge(
    state: ConnectionState,
    modifier: Modifier = Modifier
) {
    val colors = LocalTelemetryColors.current
    val (label, dotColor) = when (state) {
        ConnectionState.CONNECTED -> "Connected" to colors.charging
        ConnectionState.CONNECTING -> "Connecting" to colors.idle
        ConnectionState.DISCOVERING -> "Discovering" to colors.idle
        ConnectionState.ERROR -> "Error" to colors.fault
        ConnectionState.DISCONNECTED -> "Disconnected" to MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = dotColor.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, dotColor.copy(alpha = 0.35f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = dotColor,
                maxLines = 1
            )
        }
    }
}

@Composable
fun SocRadialGauge(
    socPercent: Double?,
    packVoltage: Double?,
    current: Double?,
    powerWatts: Double?,
    chargeState: BatteryChargeState,
    hasFault: Boolean,
    modifier: Modifier = Modifier
) {
    val telemetryColors = LocalTelemetryColors.current
    val accent = when {
        hasFault -> telemetryColors.fault
        chargeState == BatteryChargeState.CHARGING -> telemetryColors.charging
        chargeState == BatteryChargeState.DISCHARGING -> telemetryColors.discharging
        else -> telemetryColors.idle
    }
    val trackColor = telemetryColors.gaugeTrack
    val targetFraction = ((socPercent ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f)
    val animatedFraction by animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = spring(stiffness = 220f),
        label = "soc_arc"
    )

    Box(
        modifier = modifier.size(196.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(196.dp)) {
            val strokePx = 14.dp.toPx()
            val inset = strokePx / 2f + 4.dp.toPx()
            val arcSize = Size(size.width - inset * 2, size.height - inset * 2)
            val topLeft = Offset(inset, inset)

            // Background arc (240 deg sweep from 150 deg)
            drawArc(
                color = trackColor,
                startAngle = 150f,
                sweepAngle = 240f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round)
            )

            if (socPercent != null && animatedFraction > 0.005f) {
                drawArc(
                    brush = Brush.sweepGradient(
                        colors = listOf(accent.copy(alpha = 0.7f), accent, accent)
                    ),
                    startAngle = 150f,
                    sweepAngle = 240f * animatedFraction,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = socPercent?.let { "%.0f%%".format(Locale.US, it) } ?: "--%",
                fontFamily = JetBrainsMonoFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 36.sp,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = when {
                    hasFault -> "FAULT ACTIVE"
                    chargeState == BatteryChargeState.CHARGING -> "CHARGING"
                    chargeState == BatteryChargeState.DISCHARGING -> "DISCHARGING"
                    else -> "STANDBY"
                },
                style = MaterialTheme.typography.labelMedium,
                color = accent,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = packVoltage?.let { "%.2f V".format(Locale.US, it) } ?: "--.-- V",
                fontFamily = JetBrainsMonoFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurface
            )
            val flowText = buildString {
                if (current != null) {
                    val sign = if (current > 0.05) "+" else ""
                    append("$sign%.2f A".format(Locale.US, current))
                } else {
                    append("-- A")
                }
                if (powerWatts != null) {
                    append(" · %.0f W".format(Locale.US, abs(powerWatts)))
                }
            }
            Text(
                text = flowText,
                fontFamily = JetBrainsMonoFontFamily,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun CellVoltageBarChart(
    cellVoltages: List<Double>,
    balancingCells: Set<Int>,
    modifier: Modifier = Modifier
) {
    val colors = LocalTelemetryColors.current
    val surfaceVariant = MaterialTheme.colorScheme.surfaceVariant
    if (cellVoltages.isEmpty()) return

    val minV = cellVoltages.minOrNull() ?: 3.0
    val maxV = cellVoltages.maxOrNull() ?: 3.5
    val avgV = cellVoltages.average()

    // LiFePO4 visual scale centered neatly around pack range
    val floorV = (minV - 0.05).coerceAtMost(3.00).coerceAtLeast(2.40)
    val ceilV = (maxV + 0.05).coerceAtLeast(3.45).coerceAtMost(3.80)
    val span = (ceilV - floorV).coerceAtLeast(0.10)

    Column(modifier = modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(128.dp)
                .padding(horizontal = 4.dp)
        ) {
            val count = cellVoltages.size
            val gap = if (count > 8) 5.dp.toPx() else 10.dp.toPx()
            val barWidth = ((size.width - gap * (count - 1)) / count).coerceAtLeast(6.dp.toPx())

            // Average voltage reference line
            val avgRatio = ((avgV - floorV) / span).toFloat().coerceIn(0.05f, 0.95f)
            val avgY = size.height * (1f - avgRatio)
            drawLine(
                color = colors.cardStroke,
                start = Offset(0f, avgY),
                end = Offset(size.width, avgY),
                strokeWidth = 1.dp.toPx()
            )

            cellVoltages.forEachIndexed { index, v ->
                val x = index * (barWidth + gap)
                val cellNum = index + 1
                val ratio = ((v - floorV) / span).toFloat().coerceIn(0.08f, 1f)
                val barHeight = size.height * ratio
                val barTop = size.height - barHeight

                // Track background
                drawRoundRect(
                    color = surfaceVariant.copy(alpha = 0.55f),
                    topLeft = Offset(x, 0f),
                    size = Size(barWidth, size.height),
                    cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
                )

                val isBal = cellNum in balancingCells
                val isMin = v == minV && maxV - minV >= 0.005
                val isMax = v == maxV && maxV - minV >= 0.005
                val barColor = when {
                    v >= 3.60 || v <= 2.75 -> colors.fault
                    isBal -> colors.balancing
                    isMax -> colors.warning
                    isMin -> colors.idle
                    else -> colors.charging
                }

                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(x, barTop),
                    size = Size(barWidth, barHeight),
                    cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Scale: %.2fV – %.2fV".format(Locale.US, floorV, ceilV),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Avg: %.3fV".format(Locale.US, avgV),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun LiveSparklineChart(
    values: List<Double>,
    lineColor: Color,
    unitSuffix: String,
    modifier: Modifier = Modifier
) {
    val gridColor = LocalTelemetryColors.current.cardStroke
    if (values.size < 2) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(92.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (values.isEmpty()) "Waiting for live telemetry samples..." else "Capturing trend (1 sample recorded)...",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    val minVal = values.minOrNull() ?: 0.0
    val maxVal = values.maxOrNull() ?: 1.0
    val range = (maxVal - minVal).coerceAtLeast(0.05)

    Column(modifier = modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(92.dp)
                .padding(vertical = 4.dp)
        ) {
            // Midline guide
            drawLine(
                color = gridColor.copy(alpha = 0.6f),
                start = Offset(0f, size.height / 2f),
                end = Offset(size.width, size.height / 2f),
                strokeWidth = 1.dp.toPx()
            )

            val stepX = size.width / (values.size - 1).coerceAtLeast(1)
            val linePath = Path()
            val fillPath = Path()

            values.forEachIndexed { i, v ->
                val x = i * stepX
                val normalized = ((v - minVal) / range).toFloat().coerceIn(0f, 1f)
                val y = size.height - (normalized * (size.height - 8.dp.toPx()) + 4.dp.toPx())
                if (i == 0) {
                    linePath.moveTo(x, y)
                    fillPath.moveTo(x, size.height)
                    fillPath.lineTo(x, y)
                } else {
                    linePath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }
            fillPath.lineTo(size.width, size.height)
            fillPath.close()

            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(
                    colors = listOf(lineColor.copy(alpha = 0.25f), Color.Transparent)
                )
            )
            drawPath(
                path = linePath,
                color = lineColor,
                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Min: %.2f%s".format(Locale.US, minVal, unitSuffix),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "${values.size} live pts",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Max: %.2f%s".format(Locale.US, maxVal, unitSuffix),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun MetricTile(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
    subtitle: String? = null,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, LocalTelemetryColors.current.cardStroke.copy(alpha = 0.7f))
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                fontFamily = JetBrainsMonoFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                color = valueColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun RenameBatteryDialog(
    initialName: String,
    bleName: String,
    macAddress: String,
    title: String = "Rename Battery",
    confirmLabel: String = "Save Name",
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var nameInput by remember(initialName) { mutableStateOf(initialName) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = title, style = MaterialTheme.typography.titleLarge)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "BLE Device: $bleName ($macAddress)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it.take(36) },
                    label = { Text("Custom Battery Name") },
                    placeholder = { Text("e.g., Bank 1 - Front Left") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("rename_battery_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = nameInput.trim()
                    if (trimmed.isNotEmpty()) onConfirm(trimmed)
                },
                enabled = nameInput.trim().isNotEmpty(),
                modifier = Modifier.testTag("rename_battery_confirm_button")
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("rename_battery_cancel_button")
            ) {
                Text("Cancel")
            }
        }
    )
}
