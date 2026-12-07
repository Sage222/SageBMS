package com.example.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.ble.protocol.CrcUtils.toHexString
import com.example.ble.protocol.DalyBmsProtocol
import com.example.ble.protocol.JbdBmsProtocol
import com.example.ble.protocol.TdtBmsProtocol
import com.example.model.BatterySessionState
import com.example.model.BlePacketLogEntry
import com.example.model.BmsProtocolType
import com.example.model.BmsTelemetry
import com.example.model.ConnectionState
import com.example.model.PacketDirection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages simultaneous independent BLE GATT connections to multiple HumsiENK / BMS_BLE-HA
 * LiFePO4 batteries, supporting TDT (primary HumsiENK), JBD, and Daly protocols with
 * automatic protocol probing, cached head-byte selection, continuous polling, and raw packet logging.
 */
class BmsConnectionManager(
    private val context: Context,
    private val onTelemetryCaptured: suspend (macAddress: String, telemetry: BmsTelemetry) -> Unit,
    private val onProtocolDetected: suspend (macAddress: String, protocol: BmsProtocolType, tdtHead: Byte?) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val clients = ConcurrentHashMap<String, BatteryGattClient>()

    private val _sessions = MutableStateFlow<Map<String, BatterySessionState>>(emptyMap())
    val sessions: StateFlow<Map<String, BatterySessionState>> = _sessions.asStateFlow()

    @Volatile
    var pollIntervalSeconds: Int = 5

    fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun connect(
        macAddress: String,
        preferredProtocol: BmsProtocolType = BmsProtocolType.AUTO,
        cachedTdtHead: Byte? = null
    ) {
        if (!hasConnectPermission()) {
            updateSession(macAddress) {
                it.copy(
                    connectionState = ConnectionState.ERROR,
                    errorMessage = "Missing BLUETOOTH_CONNECT permission."
                )
            }
            return
        }
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            updateSession(macAddress) {
                it.copy(
                    connectionState = ConnectionState.ERROR,
                    errorMessage = "Bluetooth is turned off."
                )
            }
            return
        }

        // Disconnect any stale client for this MAC before creating a fresh connection
        clients.remove(macAddress)?.close()

        val device = try {
            adapter.getRemoteDevice(macAddress)
        } catch (e: IllegalArgumentException) {
            updateSession(macAddress) {
                it.copy(
                    connectionState = ConnectionState.ERROR,
                    errorMessage = "Invalid Bluetooth MAC address: $macAddress"
                )
            }
            return
        }

        val client = BatteryGattClient(
            macAddress = macAddress,
            device = device,
            preferredProtocol = preferredProtocol,
            cachedTdtHead = cachedTdtHead
        )
        clients[macAddress] = client
        client.connect()
    }

    fun connectMultiple(targets: List<Triple<String, BmsProtocolType, Byte?>>) {
        scope.launch {
            for ((index, target) in targets.withIndex()) {
                val existingState = _sessions.value[target.first]?.connectionState
                if (existingState == ConnectionState.CONNECTED ||
                    existingState == ConnectionState.CONNECTING ||
                    existingState == ConnectionState.DISCOVERING
                ) {
                    continue
                }
                connect(target.first, target.second, target.third)
                if (index < targets.lastIndex) {
                    delay(650L)
                }
            }
        }
    }

    fun disconnect(macAddress: String) {
        clients.remove(macAddress)?.close()
        updateSession(macAddress) {
            it.copy(
                connectionState = ConnectionState.DISCONNECTED,
                errorMessage = null
            )
        }
    }

    fun disconnectAll() {
        val macs = clients.keys.toList()
        for (mac in macs) {
            disconnect(mac)
        }
    }

    fun pollNow(macAddress: String) {
        clients[macAddress]?.triggerImmediatePoll()
    }

    fun clearLogs(macAddress: String) {
        updateSession(macAddress) { it.copy(packetLogs = emptyList()) }
    }

    fun shutdown() {
        disconnectAll()
        scope.cancel()
    }

    private fun updateSession(macAddress: String, transform: (BatterySessionState) -> BatterySessionState) {
        _sessions.update { map ->
            val current = map[macAddress] ?: BatterySessionState(macAddress = macAddress)
            map + (macAddress to transform(current))
        }
    }

    private fun appendLog(macAddress: String, direction: PacketDirection, hex: String, note: String) {
        val entry = BlePacketLogEntry(
            timestampMs = System.currentTimeMillis(),
            direction = direction,
            hex = hex,
            note = note
        )
        updateSession(macAddress) { session ->
            val updated = (session.packetLogs + entry).takeLast(80)
            session.copy(packetLogs = updated)
        }
    }

    private inner class BatteryGattClient(
        private val macAddress: String,
        private val device: BluetoothDevice,
        private val preferredProtocol: BmsProtocolType,
        private val cachedTdtHead: Byte?
    ) {
        private var gatt: BluetoothGatt? = null
        private var channel: BmsGattUuids.GattChannel? = null
        private var pollingJob: Job? = null
        private var initJob: Job? = null
        private val ioMutex = Mutex()

        @Volatile
        private var activeProtocol: BmsProtocolType? = null

        @Volatile
        private var activeTdtHead: Byte = cachedTdtHead ?: TdtBmsProtocol.HEAD_PRIMARY

        @Volatile
        private var currentTelemetry: BmsTelemetry = BmsTelemetry()

        @Volatile
        private var isClosed = false

        private val tdtAssembler = TdtBmsProtocol.FrameAssembler()
        private val jbdAssembler = JbdBmsProtocol.FrameAssembler()
        private val dalyAssembler = DalyBmsProtocol.FrameAssembler()
        private val dalyCells = mutableMapOf<Int, Double>()
        private val dalyTemps = mutableMapOf<Int, Double>()

        private var descriptorWriteDeferred: CompletableDeferred<Boolean>? = null
        private var pendingFrameSignal: CompletableDeferred<Boolean>? = null
        private var expectedCmdByte: Byte? = null
        private var expectedProtocolForSignal: BmsProtocolType? = null
        private var infoQueried = false

        private val gattCallback = object : BluetoothGattCallback() {
            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (isClosed) return
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        appendLog(macAddress, PacketDirection.INFO, "", "GATT connected (status=$status). Requesting MTU 517...")
                        updateSession(macAddress) {
                            it.copy(
                                connectionState = ConnectionState.DISCOVERING,
                                errorMessage = null
                            )
                        }
                        try {
                            val mtuOk = gatt.requestMtu(517)
                            if (!mtuOk) {
                                gatt.discoverServices()
                            }
                        } catch (t: Throwable) {
                            appendLog(macAddress, PacketDirection.ERROR, "", "MTU request failed: ${t.message}")
                            try {
                                gatt.discoverServices()
                            } catch (_: Throwable) {
                            }
                        }
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        pollingJob?.cancel()
                        initJob?.cancel()
                        val err = if (status != BluetoothGatt.GATT_SUCCESS && !isClosed) {
                            "Link dropped (GATT status $status)"
                        } else null
                        appendLog(
                            macAddress,
                            if (err != null) PacketDirection.ERROR else PacketDirection.INFO,
                            "",
                            err ?: "GATT disconnected"
                        )
                        try {
                            gatt.close()
                        } catch (_: Throwable) {
                        }
                        clients.remove(macAddress, this@BatteryGattClient)
                        updateSession(macAddress) {
                            it.copy(
                                connectionState = if (err != null) ConnectionState.ERROR else ConnectionState.DISCONNECTED,
                                errorMessage = err
                            )
                        }
                    }
                }
            }

            @SuppressLint("MissingPermission")
            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                if (isClosed) return
                updateSession(macAddress) { it.copy(mtu = mtu) }
                appendLog(macAddress, PacketDirection.INFO, "", "MTU negotiated: $mtu (status=$status). Discovering services...")
                try {
                    gatt.discoverServices()
                } catch (t: Throwable) {
                    failConnection("Service discovery failed: ${t.message}")
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (isClosed) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    failConnection("GATT service discovery failed (status $status).")
                    return
                }
                val serviceSummary = gatt.services.map { svc ->
                    val chars = svc.characteristics.joinToString(",") { BmsGattUuids.shortUuid(it.uuid) }
                    "${BmsGattUuids.shortUuid(svc.uuid)} [$chars]"
                }
                updateSession(macAddress) { it.copy(discoveredServices = serviceSummary) }
                appendLog(macAddress, PacketDirection.INFO, "", "Services: ${serviceSummary.joinToString(" | ")}")

                val resolved = BmsGattUuids.resolveChannel(gatt, preferredProtocol)
                if (resolved == null) {
                    failConnection("No compatible BMS notify/write GATT characteristics found on this device.")
                    return
                }
                channel = resolved
                appendLog(
                    macAddress,
                    PacketDirection.INFO,
                    "",
                    "Selected ${BmsGattUuids.shortUuid(resolved.serviceUuid)} RX=${BmsGattUuids.shortUuid(resolved.rxCharacteristic.uuid)} TX=${BmsGattUuids.shortUuid(resolved.txCharacteristic.uuid)}"
                )

                initJob = scope.launch {
                    enableNotificationsAndStartPolling(gatt, resolved)
                }
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                descriptorWriteDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                handleIncomingBytes(value)
            }

            @Deprecated("Deprecated in Android 13, kept for API 24-32 compatibility")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    characteristic.value?.let { handleIncomingBytes(it) }
                }
            }
        }

        @SuppressLint("MissingPermission")
        fun connect() {
            updateSession(macAddress) {
                it.copy(
                    connectionState = ConnectionState.CONNECTING,
                    errorMessage = null
                )
            }
            appendLog(macAddress, PacketDirection.INFO, "", "Opening BLE GATT link to $macAddress...")
            try {
                gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } catch (se: SecurityException) {
                failConnection("Bluetooth permission denied: ${se.message}")
            } catch (t: Throwable) {
                failConnection("Failed to open GATT connection: ${t.message}")
            }
        }

        @SuppressLint("MissingPermission")
        fun close() {
            isClosed = true
            pollingJob?.cancel()
            initJob?.cancel()
            descriptorWriteDeferred?.cancel()
            pendingFrameSignal?.cancel()
            try {
                gatt?.disconnect()
            } catch (_: Throwable) {
            }
            try {
                gatt?.close()
            } catch (_: Throwable) {
            }
            gatt = null
        }

        fun triggerImmediatePoll() {
            val g = gatt ?: return
            val ch = channel ?: return
            val proto = activeProtocol ?: return
            scope.launch {
                ioMutex.withLock {
                    if (!isClosed) {
                        executePollCycle(g, ch, proto)
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        private suspend fun enableNotificationsAndStartPolling(
            gatt: BluetoothGatt,
            ch: BmsGattUuids.GattChannel
        ) {
            val localOk = try {
                gatt.setCharacteristicNotification(ch.rxCharacteristic, true)
            } catch (t: Throwable) {
                failConnection("Failed enabling notifications: ${t.message}")
                return
            }
            if (!localOk) {
                failConnection("Android refused to enable notifications on ${BmsGattUuids.shortUuid(ch.rxCharacteristic.uuid)}.")
                return
            }

            val cccd = ch.rxCharacteristic.getDescriptor(BmsGattUuids.CCCD_UUID)
            if (cccd != null) {
                val deferred = CompletableDeferred<Boolean>()
                descriptorWriteDeferred = deferred
                val enableBytes = if ((ch.rxCharacteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                }
                val wrote = writeDescriptorCompat(gatt, cccd, enableBytes)
                if (wrote) {
                    withTimeoutOrNull(3000L) { deferred.await() }
                }
                descriptorWriteDeferred = null
            }

            delay(250L)
            if (isClosed) return

            val detected = negotiateProtocol(gatt, ch)
            if (detected == null) {
                failConnection("Connected to BLE device, but BMS did not reply to TDT, JBD, or Daly commands. Check protocol override or wake battery.")
                return
            }

            activeProtocol = detected
            updateSession(macAddress) {
                it.copy(
                    connectionState = ConnectionState.CONNECTED,
                    activeProtocol = detected,
                    tdtHeadByte = if (detected == BmsProtocolType.TDT) activeTdtHead else null,
                    errorMessage = null
                )
            }
            onProtocolDetected(
                macAddress,
                detected,
                if (detected == BmsProtocolType.TDT) activeTdtHead else null
            )

            pollingJob?.cancel()
            pollingJob = scope.launch {
                // First immediate full cycle (warning frame + optional device info)
                ioMutex.withLock {
                    if (!isClosed) executePollCycle(gatt, ch, detected)
                }
                while (isActive && !isClosed) {
                    delay(pollIntervalSeconds.coerceIn(2, 60) * 1000L)
                    if (isClosed) break
                    ioMutex.withLock {
                        if (!isClosed) executePollCycle(gatt, ch, detected)
                    }
                }
            }
        }

        private suspend fun negotiateProtocol(
            gatt: BluetoothGatt,
            ch: BmsGattUuids.GattChannel
        ): BmsProtocolType? {
            val probeOrder = when (preferredProtocol) {
                BmsProtocolType.TDT -> listOf(BmsProtocolType.TDT)
                BmsProtocolType.JBD -> listOf(BmsProtocolType.JBD)
                BmsProtocolType.DALY -> listOf(BmsProtocolType.DALY)
                BmsProtocolType.AUTO -> when (ch.suggestedProtocol) {
                    BmsProtocolType.JBD -> listOf(BmsProtocolType.JBD, BmsProtocolType.TDT, BmsProtocolType.DALY)
                    BmsProtocolType.DALY -> listOf(BmsProtocolType.DALY, BmsProtocolType.TDT, BmsProtocolType.JBD)
                    else -> listOf(BmsProtocolType.TDT, BmsProtocolType.JBD, BmsProtocolType.DALY)
                }
            }

            for (proto in probeOrder) {
                if (isClosed) return null
                when (proto) {
                    BmsProtocolType.TDT -> {
                        val headOrder = buildList {
                            cachedTdtHead?.let { add(it) }
                            TdtBmsProtocol.CMD_HEADS.forEach { if (it !in this) add(it) }
                        }
                        for (head in headOrder) {
                            if (isClosed) return null
                            tdtAssembler.reset()
                            val cmd = TdtBmsProtocol.buildCommand(head, TdtBmsProtocol.CMD_ANALOG)
                            appendLog(
                                macAddress,
                                PacketDirection.INFO,
                                "",
                                "Probing TDT (head=0x%02X) 0x8C...".format(head.toInt() and 0xFF)
                            )
                            val ok = sendAndWait(gatt, ch, cmd, BmsProtocolType.TDT, TdtBmsProtocol.CMD_ANALOG, 2200L)
                            if (ok) {
                                activeTdtHead = head
                                return BmsProtocolType.TDT
                            }
                        }
                    }

                    BmsProtocolType.JBD -> {
                        jbdAssembler.reset()
                        appendLog(macAddress, PacketDirection.INFO, "", "Probing JBD 0x03...")
                        val ok = sendAndWait(gatt, ch, JbdBmsProtocol.REQ_BASIC_INFO, BmsProtocolType.JBD, JbdBmsProtocol.CMD_BASIC_INFO, 2200L)
                        if (ok) return BmsProtocolType.JBD
                    }

                    BmsProtocolType.DALY -> {
                        dalyAssembler.reset()
                        appendLog(macAddress, PacketDirection.INFO, "", "Probing Daly 0x90...")
                        val ok = sendAndWait(gatt, ch, DalyBmsProtocol.buildCommand(DalyBmsProtocol.CMD_SOC), BmsProtocolType.DALY, DalyBmsProtocol.CMD_SOC, 2200L)
                        if (ok) return BmsProtocolType.DALY
                    }

                    BmsProtocolType.AUTO -> Unit
                }
            }
            return null
        }

        private suspend fun executePollCycle(
            gatt: BluetoothGatt,
            ch: BmsGattUuids.GattChannel,
            proto: BmsProtocolType
        ) {
            var anySuccess = false
            when (proto) {
                BmsProtocolType.TDT -> {
                    tdtAssembler.reset()
                    if (sendAndWait(gatt, ch, TdtBmsProtocol.buildCommand(activeTdtHead, TdtBmsProtocol.CMD_ANALOG), BmsProtocolType.TDT, TdtBmsProtocol.CMD_ANALOG, 2500L)) {
                        anySuccess = true
                    }
                    delay(140L)
                    if (sendAndWait(gatt, ch, TdtBmsProtocol.buildCommand(activeTdtHead, TdtBmsProtocol.CMD_WARNING), BmsProtocolType.TDT, TdtBmsProtocol.CMD_WARNING, 2500L)) {
                        anySuccess = true
                    }
                    if (!infoQueried) {
                        infoQueried = true
                        delay(140L)
                        sendAndWait(gatt, ch, TdtBmsProtocol.buildCommand(activeTdtHead, TdtBmsProtocol.CMD_VERSION), BmsProtocolType.TDT, TdtBmsProtocol.CMD_VERSION, 1400L)
                        delay(120L)
                        sendAndWait(gatt, ch, TdtBmsProtocol.buildCommand(activeTdtHead, TdtBmsProtocol.CMD_MODEL), BmsProtocolType.TDT, TdtBmsProtocol.CMD_MODEL, 1400L)
                    }
                }

                BmsProtocolType.JBD -> {
                    jbdAssembler.reset()
                    if (sendAndWait(gatt, ch, JbdBmsProtocol.REQ_BASIC_INFO, BmsProtocolType.JBD, JbdBmsProtocol.CMD_BASIC_INFO, 2500L)) {
                        anySuccess = true
                    }
                    delay(140L)
                    if (sendAndWait(gatt, ch, JbdBmsProtocol.REQ_CELL_VOLTAGES, BmsProtocolType.JBD, JbdBmsProtocol.CMD_CELL_VOLTAGES, 2500L)) {
                        anySuccess = true
                    }
                    if (!infoQueried) {
                        infoQueried = true
                        delay(140L)
                        sendAndWait(gatt, ch, JbdBmsProtocol.REQ_DEVICE_NAME, BmsProtocolType.JBD, JbdBmsProtocol.CMD_DEVICE_NAME, 1500L)
                    }
                }

                BmsProtocolType.DALY -> {
                    dalyAssembler.reset()
                    dalyCells.clear()
                    dalyTemps.clear()
                    val cmds = listOf(
                        DalyBmsProtocol.CMD_SOC,
                        DalyBmsProtocol.CMD_MOS_STATUS,
                        DalyBmsProtocol.CMD_STATUS_INFO,
                        DalyBmsProtocol.CMD_CELL_VOLTAGES,
                        DalyBmsProtocol.CMD_TEMPERATURES,
                        DalyBmsProtocol.CMD_CELL_BALANCE,
                        DalyBmsProtocol.CMD_FAILURE_CODES
                    )
                    for (cmd in cmds) {
                        if (isClosed) break
                        if (sendAndWait(gatt, ch, DalyBmsProtocol.buildCommand(cmd), BmsProtocolType.DALY, cmd, 1600L)) {
                            anySuccess = true
                        }
                        delay(110L)
                    }
                }

                BmsProtocolType.AUTO -> Unit
            }

            if (anySuccess && !isClosed) {
                val snapshot = currentTelemetry.copy(timestampMs = System.currentTimeMillis())
                currentTelemetry = snapshot
                updateSession(macAddress) {
                    it.copy(
                        telemetry = snapshot,
                        pollCount = it.pollCount + 1,
                        lastPollSuccessMs = snapshot.timestampMs
                    )
                }
                onTelemetryCaptured(macAddress, snapshot)
            }
        }

        private suspend fun sendAndWait(
            gatt: BluetoothGatt,
            ch: BmsGattUuids.GattChannel,
            payload: ByteArray,
            protocol: BmsProtocolType,
            expectedCmd: Byte,
            timeoutMs: Long
        ): Boolean {
            val signal = CompletableDeferred<Boolean>()
            expectedProtocolForSignal = protocol
            expectedCmdByte = expectedCmd
            pendingFrameSignal = signal

            appendLog(macAddress, PacketDirection.TX, payload.toHexString(), "${protocol.shortLabel} cmd 0x%02X".format(expectedCmd.toInt() and 0xFF))
            val wrote = writeCharacteristicCompat(gatt, ch.txCharacteristic, payload)
            if (!wrote) {
                appendLog(macAddress, PacketDirection.ERROR, "", "GATT write failed for cmd 0x%02X".format(expectedCmd.toInt() and 0xFF))
                pendingFrameSignal = null
                return false
            }

            val received = withTimeoutOrNull(timeoutMs) { signal.await() } == true
            if (pendingFrameSignal === signal) {
                pendingFrameSignal = null
            }
            return received
        }

        private fun handleIncomingBytes(chunk: ByteArray) {
            if (isClosed || chunk.isEmpty()) return
            appendLog(macAddress, PacketDirection.RX, chunk.toHexString(), "${chunk.size}B chunk")

            val targetProto = activeProtocol ?: expectedProtocolForSignal ?: BmsProtocolType.TDT
            when (targetProto) {
                BmsProtocolType.TDT -> {
                    val frames = tdtAssembler.append(chunk)
                    for (frame in frames) {
                        when (frame.cmd) {
                            TdtBmsProtocol.CMD_ANALOG -> {
                                currentTelemetry = TdtBmsProtocol.parseAnalogPayload(frame.payload, currentTelemetry)
                            }
                            TdtBmsProtocol.CMD_WARNING -> {
                                currentTelemetry = TdtBmsProtocol.parseWarningPayload(frame.payload, currentTelemetry)
                            }
                            TdtBmsProtocol.CMD_VERSION -> {
                                TdtBmsProtocol.parseAsciiInfo(frame.payload)?.let { ver ->
                                    currentTelemetry = currentTelemetry.copy(softwareVersion = ver)
                                }
                            }
                            TdtBmsProtocol.CMD_MODEL -> {
                                TdtBmsProtocol.parseAsciiInfo(frame.payload)?.let { model ->
                                    currentTelemetry = currentTelemetry.copy(deviceModel = model)
                                }
                            }
                        }
                        if (!frame.crcValid) {
                            appendLog(macAddress, PacketDirection.INFO, "", "TDT cmd 0x%02X accepted with firmware CRC quirk".format(frame.cmd.toInt() and 0xFF))
                        }
                        if (expectedCmdByte == null || expectedCmdByte == frame.cmd) {
                            pendingFrameSignal?.complete(true)
                        }
                    }
                }

                BmsProtocolType.JBD -> {
                    val frames = jbdAssembler.append(chunk)
                    for (frame in frames) {
                        if (!frame.checksumValid) continue
                        when (frame.cmd) {
                            JbdBmsProtocol.CMD_BASIC_INFO -> {
                                currentTelemetry = JbdBmsProtocol.parseBasicInfo(frame.payload, currentTelemetry)
                            }
                            JbdBmsProtocol.CMD_CELL_VOLTAGES -> {
                                currentTelemetry = JbdBmsProtocol.parseCellVoltages(frame.payload, currentTelemetry)
                            }
                            JbdBmsProtocol.CMD_DEVICE_NAME -> {
                                currentTelemetry = JbdBmsProtocol.parseDeviceName(frame.payload, currentTelemetry)
                            }
                        }
                        if (expectedCmdByte == null || expectedCmdByte == frame.cmd) {
                            pendingFrameSignal?.complete(true)
                        }
                    }
                }

                BmsProtocolType.DALY -> {
                    val frames = dalyAssembler.append(chunk)
                    for (frame in frames) {
                        if (!frame.checksumValid) continue
                        currentTelemetry = DalyBmsProtocol.parseFrame(frame, currentTelemetry, dalyCells, dalyTemps)
                        if (expectedCmdByte == null || expectedCmdByte == frame.cmd) {
                            pendingFrameSignal?.complete(true)
                        }
                    }
                }

                BmsProtocolType.AUTO -> Unit
            }
        }

        @SuppressLint("MissingPermission")
        @Suppress("DEPRECATION")
        private fun writeCharacteristicCompat(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            bytes: ByteArray
        ): Boolean {
            val writeType = if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(characteristic, bytes, writeType) == BluetoothGatt.GATT_SUCCESS
                } else {
                    characteristic.writeType = writeType
                    characteristic.value = bytes
                    gatt.writeCharacteristic(characteristic)
                }
            } catch (_: Throwable) {
                false
            }
        }

        @SuppressLint("MissingPermission")
        @Suppress("DEPRECATION")
        private fun writeDescriptorCompat(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            bytes: ByteArray
        ): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(descriptor, bytes) == BluetoothGatt.GATT_SUCCESS
                } else {
                    descriptor.value = bytes
                    gatt.writeDescriptor(descriptor)
                }
            } catch (_: Throwable) {
                false
            }
        }

        private fun failConnection(reason: String) {
            appendLog(macAddress, PacketDirection.ERROR, "", reason)
            updateSession(macAddress) {
                it.copy(
                    connectionState = ConnectionState.ERROR,
                    errorMessage = reason
                )
            }
            close()
            clients.remove(macAddress, this)
        }
    }
}
