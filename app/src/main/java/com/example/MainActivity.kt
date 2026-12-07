package com.example

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.BluetoothSearching
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.BatteryStd
import androidx.compose.material.icons.outlined.BluetoothSearching
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.BmsViewModel
import com.example.ui.HomeTab
import com.example.ui.screens.BankOverviewScreen
import com.example.ui.screens.BatteryDetailScreen
import com.example.ui.screens.BleScannerScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.CellPulseTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CellPulseTheme {
                CellPulseApp()
            }
        }
    }
}

@Composable
fun CellPulseApp(viewModel: BmsViewModel = viewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Refresh Bluetooth permission & adapter status whenever returning to the app
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshBleStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshBleStatus()
    }

    val enableBtLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.refreshBleStatus()
    }

    val requestBlePermissions: () -> Unit = {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        permissionLauncher.launch(perms)
    }

    val requestEnableBluetooth: () -> Unit = {
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
        try {
            enableBtLauncher.launch(intent)
        } catch (_: Throwable) {
            viewModel.refreshBleStatus()
        }
    }

    val selectedBattery = remember(state.selectedBatteryMac, state.savedBatteries) {
        state.selectedBatteryMac?.let { mac ->
            state.savedBatteries.firstOrNull { it.macAddress == mac }
        }
    }

    if (selectedBattery != null) {
        val samplesFlow = remember(selectedBattery.macAddress) {
            viewModel.observeRecentSamples(selectedBattery.macAddress)
        }
        val countFlow = remember(selectedBattery.macAddress) {
            viewModel.observeSampleCount(selectedBattery.macAddress)
        }
        val recentSamples by samplesFlow.collectAsStateWithLifecycle(initialValue = emptyList())
        val sampleCount by countFlow.collectAsStateWithLifecycle(initialValue = 0)

        BatteryDetailScreen(
            battery = selectedBattery,
            session = state.sessions[selectedBattery.macAddress],
            recentSamples = recentSamples,
            totalSampleCount = sampleCount,
            useFahrenheit = state.preferences.useFahrenheit,
            onBack = viewModel::closeBatteryDetail,
            onConnect = { viewModel.connectBattery(selectedBattery) },
            onDisconnect = { viewModel.disconnectBattery(selectedBattery.macAddress) },
            onPollNow = { viewModel.pollNow(selectedBattery.macAddress) },
            onRename = { newName -> viewModel.renameBattery(selectedBattery.macAddress, newName) },
            onProtocolOverride = { proto -> viewModel.setProtocolOverride(selectedBattery.macAddress, proto) },
            onExportCsv = {
                viewModel.exportCsv(selectedBattery.macAddress, selectedBattery.customName) { csv ->
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/csv"
                        putExtra(Intent.EXTRA_SUBJECT, "${selectedBattery.customName} BMS Telemetry CSV")
                        putExtra(Intent.EXTRA_TEXT, csv)
                    }
                    context.startActivity(Intent.createChooser(shareIntent, "Export BMS CSV"))
                }
            },
            onClearHistory = { viewModel.clearSamples(selectedBattery.macAddress) },
            onClearLogs = { viewModel.clearPacketLogs(selectedBattery.macAddress) }
        )
        return
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavRail = maxWidth >= 600.dp

        val tabContent: @Composable (Modifier) -> Unit = { contentModifier ->
            when (state.selectedTab) {
                HomeTab.BANK -> BankOverviewScreen(
                    state = state,
                    onRequestPermissions = requestBlePermissions,
                    onRequestEnableBluetooth = requestEnableBluetooth,
                    onOpenScanner = { viewModel.selectTab(HomeTab.SCANNER) },
                    onConnectBattery = viewModel::connectBattery,
                    onDisconnectBattery = viewModel::disconnectBattery,
                    onConnectAll = viewModel::connectAllSaved,
                    onDisconnectAll = viewModel::disconnectAll,
                    onOpenBatteryDetail = viewModel::openBatteryDetail,
                    onRenameBattery = viewModel::renameBattery,
                    onRemoveBattery = viewModel::removeBattery,
                    modifier = contentModifier
                )

                HomeTab.SCANNER -> BleScannerScreen(
                    state = state,
                    onRequestPermissions = requestBlePermissions,
                    onRequestEnableBluetooth = requestEnableBluetooth,
                    onStartScan = viewModel::startScan,
                    onStopScan = viewModel::stopScan,
                    onToggleShowAll = viewModel::setShowAllBleDevices,
                    onConnectAndSave = viewModel::connectDiscoveredDevice,
                    onSaveOnly = viewModel::saveDiscoveredDeviceOnly,
                    onDisconnect = viewModel::disconnectBattery,
                    modifier = contentModifier
                )

                HomeTab.SETTINGS -> SettingsScreen(
                    preferences = state.preferences,
                    onSetUseFahrenheit = viewModel::setUseFahrenheit,
                    onSetPollInterval = viewModel::setPollIntervalSeconds,
                    onSetBankTopology = viewModel::setBankTopology,
                    onSetAutoRecord = viewModel::setAutoRecordTelemetry,
                    onClearAllHistory = viewModel::clearAllSamples,
                    modifier = contentModifier
                )
            }
        }

        if (useNavRail) {
            Scaffold(
                contentWindowInsets = WindowInsets.safeDrawing,
                floatingActionButton = {
                    if (state.selectedTab == HomeTab.BANK) {
                        FloatingActionButton(
                            onClick = { viewModel.selectTab(HomeTab.SCANNER) },
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.testTag("fab_scan_bms")
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.action_scan_start))
                        }
                    }
                }
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    NavigationRail {
                        NavigationRailItem(
                            selected = state.selectedTab == HomeTab.BANK,
                            onClick = { viewModel.selectTab(HomeTab.BANK) },
                            icon = {
                                Icon(
                                    if (state.selectedTab == HomeTab.BANK) Icons.Filled.BatteryStd else Icons.Outlined.BatteryStd,
                                    contentDescription = stringResource(R.string.tab_bank)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_bank)) },
                            modifier = Modifier.testTag("nav_tab_bank")
                        )
                        NavigationRailItem(
                            selected = state.selectedTab == HomeTab.SCANNER,
                            onClick = { viewModel.selectTab(HomeTab.SCANNER) },
                            icon = {
                                Icon(
                                    if (state.selectedTab == HomeTab.SCANNER) Icons.Filled.BluetoothSearching else Icons.Outlined.BluetoothSearching,
                                    contentDescription = stringResource(R.string.tab_scanner)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_scanner)) },
                            modifier = Modifier.testTag("nav_tab_scanner")
                        )
                        NavigationRailItem(
                            selected = state.selectedTab == HomeTab.SETTINGS,
                            onClick = { viewModel.selectTab(HomeTab.SETTINGS) },
                            icon = {
                                Icon(
                                    if (state.selectedTab == HomeTab.SETTINGS) Icons.Filled.Settings else Icons.Outlined.Settings,
                                    contentDescription = stringResource(R.string.tab_settings)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_settings)) },
                            modifier = Modifier.testTag("nav_tab_settings")
                        )
                    }
                    tabContent(Modifier.weight(1f))
                }
            }
        } else {
            Scaffold(
                contentWindowInsets = WindowInsets.safeDrawing,
                floatingActionButton = {
                    if (state.selectedTab == HomeTab.BANK) {
                        FloatingActionButton(
                            onClick = { viewModel.selectTab(HomeTab.SCANNER) },
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.testTag("fab_scan_bms")
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.action_scan_start))
                        }
                    }
                },
                bottomBar = {
                    NavigationBar {
                        NavigationBarItem(
                            selected = state.selectedTab == HomeTab.BANK,
                            onClick = { viewModel.selectTab(HomeTab.BANK) },
                            icon = {
                                Icon(
                                    if (state.selectedTab == HomeTab.BANK) Icons.Filled.BatteryStd else Icons.Outlined.BatteryStd,
                                    contentDescription = stringResource(R.string.tab_bank)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_bank)) },
                            modifier = Modifier.testTag("nav_tab_bank")
                        )
                        NavigationBarItem(
                            selected = state.selectedTab == HomeTab.SCANNER,
                            onClick = { viewModel.selectTab(HomeTab.SCANNER) },
                            icon = {
                                Icon(
                                    if (state.selectedTab == HomeTab.SCANNER) Icons.Filled.BluetoothSearching else Icons.Outlined.BluetoothSearching,
                                    contentDescription = stringResource(R.string.tab_scanner)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_scanner)) },
                            modifier = Modifier.testTag("nav_tab_scanner")
                        )
                        NavigationBarItem(
                            selected = state.selectedTab == HomeTab.SETTINGS,
                            onClick = { viewModel.selectTab(HomeTab.SETTINGS) },
                            icon = {
                                Icon(
                                    if (state.selectedTab == HomeTab.SETTINGS) Icons.Filled.Settings else Icons.Outlined.Settings,
                                    contentDescription = stringResource(R.string.tab_settings)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_settings)) },
                            modifier = Modifier.testTag("nav_tab_settings")
                        )
                    }
                }
            ) { innerPadding ->
                tabContent(Modifier.padding(innerPadding))
            }
        }
    }
}
