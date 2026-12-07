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
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.example.ble.protocol.CrcUtils.toHexString
import com.example.ble.protocol.DalyBmsProtocol
import com.example.ble.protocol.HumsienkBmcProtocol
import com.example.ble.protocol.JbdBmsProtocol
import com.example.ble.protocol.ReadOnlyCommandGuard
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
 * Manages simultaneous independent READ-ONLY BLE GATT connections to multiple HumsiENK / BMS_BLE-HA
 * LiFePO4 batteries, supporting JBD (0xFF00), HumsiENK BMC (0xAA / 0x0001), TDT (0x7E/0x1E / 0xFFF0),
 * and Daly (0xA5) protocols with multi-service auto-probing, transient GATT retry handling,
 * serialized GATT I/O, and hard read-only TX enforcement via [ReadOnlyCommandGuard].
 */
class BmsConnectionManager(
    private val context: Context,
    private val onTelemetryCaptured: suspend (macAddress: String, telemetry: BmsTelemetry) -> Unit,
    private val onProtocolDetected: suspend (macAddress: String, protocol: BmsProtocolType, tdtHead: Byte?) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val clients = ConcurrentHashMap<String, BatteryGattClient>()

    private val _sessions = MutableStateFlow<Map<String, BatterySessionState>>(emptyMap())
    val sessions: StateFlow<Map<String, BatterySessionState>> = _sessions.asStateFlow()

    @Volatile
    var pollIntervalSeconds: Int = 5

    companion object {
        private const val MAX_CONNECT_RETRIES = 2
        private const val RETRY_BACKOFF_MS = 1200L
        private const val DISCOVERY_SETTLE_MS = 500L
        private val TRANSIENT_GATT_STATUSES = setOf(
            147, // GATT_CONNECTION_TIMEOUT (0x93)
            133, // GATT_ERROR (0x85)
            8,   // HCI_ERR_CONN_TIMEOUT (supervision timeout)
            19,  // HCI_ERR_PEER_USER (remote terminated)
            22,  // HCI_ERR_CONN_CAUSE_LOCAL_HOST
            62   // HCI_ERR_CONN_FAILED_ESTABLISHMENT
        )
    }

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
                    delay(800L)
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
            val updated = (session.packetLogs + entry).takeLast(120)
            session.copy(packetLogs = updated)
        }
    }

    private fun formatGattDropMessage(status: Int): String = when (status) {
        147 -> "Link dropped (GATT status 147 — connection timeout)"
        133 -> "Link dropped (GATT status 133 — BLE stack error)"
        8 -> "Link dropped (GATT status 8 — supervision timeout)"
        19 -> "Link dropped (GATT status 19 — BMS closed connection)"
        22 -> "Link dropped (GATT status 22 — local Bluetooth reset)"
        62 -> "Link dropped (GATT status 62 — failed to establish link)"
        else -> "Link dropped (GATT status $status)"
    }

    private fun formatCharProps(c: BluetoothGattCharacteristic): String {
        val p = c.properties
        val flags = buildList {
            if ((p and BluetoothGattCharacteristic.PROPERTY_READ) != 0) add("R")
            if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) add("W")
            if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) add("WNR")
            if ((p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) add("N")
            if ((p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) add("I")
        }
        return if (flags.isEmpty()) "" else "(${flags.joinToString("/")})"
    }

    private inner class BatteryGattClient(
        private val macAddress: String,
        private val device: BluetoothDevice,
        private val preferredProtocol: BmsProtocolType,
        private val cachedTdtHead: Byte?
    ) {
        @Volatile
        private var gatt: BluetoothGatt? = null
        private var channel: BmsGattUuids.GattChannel? = null
        private var pollingJob: Job? = null
        private var initJob: Job? = null
        private var retryJob: Job? = null
        private val ioMutex = Mutex()

        @Volatile
        private var activeProtocol: BmsProtocolType? = null

        @Volatile
        private var activeTdtHead: Byte = cachedTdtHead ?: TdtBmsProtocol.HEAD_PRIMARY

        @Volatile
        private var currentTelemetry: BmsTelemetry = BmsTelemetry()

        @Volatile
        private var isClosed = false

        @Volatile
        private var hasEstablishedLink = false

        private var retryAttempt = 0

        private val tdtAssembler = TdtBmsProtocol.FrameAssembler()
        private val jbdAssembler = JbdBmsProtocol.FrameAssembler()
        private val dalyAssembler = DalyBmsProtocol.FrameAssembler()
        private val bmcAssembler = HumsienkBmcProtocol.FrameAssembler()
        private val dalyCells = mutableMapOf<Int, Double>()
        private val dalyTemps = mutableMapOf<Int, Double>()

        @Volatile
        private var descriptorWriteDeferred: CompletableDeferred<Boolean>? = null

        @Volatile
        private var characteristicWriteDeferred: CompletableDeferred<Boolean>? = null

        @Volatile
        private var pendingFrameSignal: CompletableDeferred<Boolean>? = null

        @Volatile
        private var expectedCmdByte: Byte? = null

        @Volatile
        private var expectedProtocolForSignal: BmsProtocolType? = null

        private var infoQueried = false

        private val gattCallback = object : BluetoothGattCallback() {
            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(cbGatt: BluetoothGatt, status: Int, newState: Int) {
                val activeGatt = this@BatteryGattClient.gatt
                if (activeGatt != null && cbGatt !== activeGatt) {
                    // Ignore stale callback from an earlier closed retry instance
                    try {
                        cbGatt.close()
                    } catch (_: Throwable) {
                    }
                    return
                }
                if (isClosed) return

                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            appendLog(
                                macAddress,
                                PacketDirection.ERROR,
                                "",
                                "Connected callback reported non-zero status=$status"
                            )
                        }
                        appendLog(
                            macAddress,
                            PacketDirection.INFO,
                            "",
                            "GATT connected (status=$status). Waiting ${DISCOVERY_SETTLE_MS}ms before service discovery (no MTU clash)..."
                        )
                        updateSession(macAddress) {
                            it.copy(
                                connectionState = ConnectionState.DISCOVERING,
                                errorMessage = null
                            )
                        }

                        // Do NOT call requestMtu(517) here: on Android 14-16 with HumsiENK HS* modules,
                        // an immediate MTU exchange collides with peripheral link negotiation and drops
                        // the link with GATT status 147 (GATT_CONNECTION_TIMEOUT).
                        initJob?.cancel()
                        initJob = scope.launch {
                            delay(DISCOVERY_SETTLE_MS)
                            if (isClosed || this@BatteryGattClient.gatt !== cbGatt) return@launch
                            mainHandler.post {
                                if (isClosed || this@BatteryGattClient.gatt !== cbGatt) return@post
                                try {
                                    val started = cbGatt.discoverServices()
                                    if (!started) {
                                        failConnection("Android BLE refused to start GATT service discovery.")
                                    }
                                } catch (t: Throwable) {
                                    failConnection("Service discovery failed: ${t.message}")
                                }
                            }
                        }
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        pollingJob?.cancel()
                        initJob?.cancel()
                        descriptorWriteDeferred?.complete(false)
                        characteristicWriteDeferred?.complete(false)
                        pendingFrameSignal?.complete(false)

                        try {
                            cbGatt.close()
                        } catch (_: Throwable) {
                        }
                        if (this@BatteryGattClient.gatt === cbGatt) {
                            this@BatteryGattClient.gatt = null
                        }

                        if (!isClosed && !hasEstablishedLink && status in TRANSIENT_GATT_STATUSES && retryAttempt < MAX_CONNECT_RETRIES) {
                            retryAttempt++
                            appendLog(
                                macAddress,
                                PacketDirection.INFO,
                                "",
                                "Transient GATT status $status — retrying ($retryAttempt/$MAX_CONNECT_RETRIES) in ${RETRY_BACKOFF_MS}ms..."
                            )
                            updateSession(macAddress) {
                                it.copy(
                                    connectionState = ConnectionState.CONNECTING,
                                    errorMessage = null
                                )
                            }
                            retryJob?.cancel()
                            retryJob = scope.launch {
                                delay(RETRY_BACKOFF_MS)
                                if (!isClosed) {
                                    openGattConnection()
                                }
                            }
                            return
                        }

                        val err = if (status != BluetoothGatt.GATT_SUCCESS && !isClosed) {
                            formatGattDropMessage(status)
                        } else null

                        appendLog(
                            macAddress,
                            if (err != null) PacketDirection.ERROR else PacketDirection.INFO,
                            "",
                            err ?: "GATT disconnected"
                        )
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

            override fun onMtuChanged(cbGatt: BluetoothGatt, mtu: Int, status: Int) {
                if (isClosed || cbGatt !== this@BatteryGattClient.gatt) return
                updateSession(macAddress) { it.copy(mtu = mtu) }
                appendLog(macAddress, PacketDirection.INFO, "", "MTU updated by peer: $mtu (status=$status)")
            }

            override fun onServicesDiscovered(cbGatt: BluetoothGatt, status: Int) {
                if (isClosed || cbGatt !== this@BatteryGattClient.gatt) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    failConnection("GATT service discovery failed (status $status).")
                    return
                }
                val serviceSummary = cbGatt.services.map { svc ->
                    val chars = svc.characteristics.joinToString(",") {
                        "${BmsGattUuids.shortUuid(it.uuid)}${formatCharProps(it)}"
                    }
                    "${BmsGattUuids.shortUuid(svc.uuid)} [$chars]"
                }
                updateSession(macAddress) { it.copy(discoveredServices = serviceSummary) }
                appendLog(macAddress, PacketDirection.INFO, "", "Services: ${serviceSummary.joinToString(" | ")}")

                val candidates = BmsGattUuids.resolveAllChannels(cbGatt, preferredProtocol)
                if (candidates.isEmpty()) {
                    failConnection("No compatible BMS notify/write GATT characteristics found on this device.")
                    return
                }

                initJob?.cancel()
                initJob = scope.launch {
                    negotiateAcrossChannelsAndStartPolling(cbGatt, candidates)
                }
            }

            override fun onDescriptorWrite(cbGatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (cbGatt !== this@BatteryGattClient.gatt) return
                descriptorWriteDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onCharacteristicWrite(
                cbGatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (cbGatt !== this@BatteryGattClient.gatt) return
                characteristicWriteDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onCharacteristicChanged(
                cbGatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                if (cbGatt !== this@BatteryGattClient.gatt) return
                handleIncomingBytes(value)
            }

            @Deprecated("Deprecated in Android 13, kept for API 24-32 compatibility")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(
                cbGatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                if (cbGatt !== this@BatteryGattClient.gatt) return
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    characteristic.value?.let { handleIncomingBytes(it) }
                }
            }
        }

        fun connect() {
            retryAttempt = 0
            hasEstablishedLink = false
            updateSession(macAddress) {
                it.copy(
                    connectionState = ConnectionState.CONNECTING,
                    errorMessage = null
                )
            }
            openGattConnection()
        }

        @SuppressLint("MissingPermission")
        private fun openGattConnection() {
            if (isClosed) return
            val attemptSuffix = if (retryAttempt > 0) " (attempt ${retryAttempt + 1}/${MAX_CONNECT_RETRIES + 1})" else ""
            appendLog(macAddress, PacketDirection.INFO, "", "Opening read-only BLE GATT link to $macAddress$attemptSuffix...")
            mainHandler.post {
                if (isClosed) return@post
                try {
                    val created = device.connectGatt(
                        context,
                        false,
                        gattCallback,
                        BluetoothDevice.TRANSPORT_LE
                    )
                    if (created == null) {
                        failConnection("BluetoothDevice.connectGatt() returned null.")
                    } else {
                        gatt = created
                    }
                } catch (se: SecurityException) {
                    failConnection("Bluetooth permission denied: ${se.message}")
                } catch (t: Throwable) {
                    failConnection("Failed to open GATT connection: ${t.message}")
                }
            }
        }

        @SuppressLint("MissingPermission")
        fun close() {
            isClosed = true
            retryJob?.cancel()
            pollingJob?.cancel()
            initJob?.cancel()
            descriptorWriteDeferred?.cancel()
            characteristicWriteDeferred?.cancel()
            pendingFrameSignal?.cancel()
            val g = gatt
            gatt = null
            if (g != null) {
                mainHandler.post {
                    try {
                        g.disconnect()
                    } catch (_: Throwable) {
                    }
                    try {
                        g.close()
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        fun triggerImmediatePoll() {
            val g = gatt ?: return
            val ch = channel ?: return
            val proto = activeProtocol ?: return
            scope.launch {
                ioMutex.withLock {
                    if (!isClosed && gatt === g) {
                        executePollCycle(g, ch, proto)
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        private suspend fun negotiateAcrossChannelsAndStartPolling(
            cbGatt: BluetoothGatt,
            candidates: List<BmsGattUuids.GattChannel>
        ) {
            var matchedChannel: BmsGattUuids.GattChannel? = null
            var matchedProtocol: BmsProtocolType? = null

            for (candidate in candidates) {
                if (isClosed || gatt !== cbGatt) return

                appendLog(
                    macAddress,
                    PacketDirection.INFO,
                    "",
                    "Trying channel ${BmsGattUuids.shortUuid(candidate.serviceUuid)} RX=${BmsGattUuids.shortUuid(candidate.rxCharacteristic.uuid)} TX=${BmsGattUuids.shortUuid(candidate.txCharacteristic.uuid)}"
                )

                val notifyOk = setNotificationsEnabled(cbGatt, candidate.rxCharacteristic, true)
                if (!notifyOk) {
                    appendLog(
                        macAddress,
                        PacketDirection.INFO,
                        "",
                        "Could not enable notifications on ${BmsGattUuids.shortUuid(candidate.rxCharacteristic.uuid)}, skipping channel."
                    )
                    continue
                }

                delay(250L)
                if (isClosed || gatt !== cbGatt) return

                val protocolsToTry = when (preferredProtocol) {
                    BmsProtocolType.AUTO -> candidate.probeOrder
                    else -> listOf(preferredProtocol)
                }

                val detected = negotiateProtocolOnChannel(cbGatt, candidate, protocolsToTry)
                if (detected != null) {
                    matchedChannel = candidate
                    matchedProtocol = detected
                    break
                }

                // Cleanly disable notifications before moving to the next GATT service candidate
                setNotificationsEnabled(cbGatt, candidate.rxCharacteristic, false)
                delay(120L)
            }

            if (isClosed || gatt !== cbGatt) return

            if (matchedChannel == null || matchedProtocol == null) {
                failConnection(
                    "Connected to BLE device, but BMS did not reply across ${candidates.size} GATT service(s) " +
                        "(tried JBD, HumsiENK BMC, TDT, Daly). Check Protocol Selection or wake battery."
                )
                return
            }

            channel = matchedChannel
            activeProtocol = matchedProtocol
            hasEstablishedLink = true

            appendLog(
                macAddress,
                PacketDirection.INFO,
                "",
                "Locked onto ${matchedProtocol.displayName} via ${BmsGattUuids.shortUuid(matchedChannel.serviceUuid)} (Read-Only mode)"
            )

            updateSession(macAddress) {
                it.copy(
                    connectionState = ConnectionState.CONNECTED,
                    activeProtocol = matchedProtocol,
                    tdtHeadByte = if (matchedProtocol == BmsProtocolType.TDT) activeTdtHead else null,
                    errorMessage = null
                )
            }
            onProtocolDetected(
                macAddress,
                matchedProtocol,
                if (matchedProtocol == BmsProtocolType.TDT) activeTdtHead else null
            )

            pollingJob?.cancel()
            pollingJob = scope.launch {
                ioMutex.withLock {
                    if (!isClosed && gatt === cbGatt) {
                        executePollCycle(cbGatt, matchedChannel, matchedProtocol)
                    }
                }
                while (isActive && !isClosed && gatt === cbGatt) {
                    delay(pollIntervalSeconds.coerceIn(2, 60) * 1000L)
                    if (isClosed || gatt !== cbGatt) break
                    ioMutex.withLock {
                        if (!isClosed && gatt === cbGatt) {
                            executePollCycle(cbGatt, matchedChannel, matchedProtocol)
                        }
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        private suspend fun setNotificationsEnabled(
            cbGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            enable: Boolean
        ): Boolean {
            val localOk = try {
                cbGatt.setCharacteristicNotification(characteristic, enable)
            } catch (t: Throwable) {
                appendLog(macAddress, PacketDirection.ERROR, "", "setCharacteristicNotification($enable) threw: ${t.message}")
                false
            }
            if (!localOk) return false

            val cccd = characteristic.getDescriptor(BmsGattUuids.CCCD_UUID) ?: return true
            val deferred = CompletableDeferred<Boolean>()
            descriptorWriteDeferred = deferred
            val value = if (enable) {
                if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                }
            } else {
                BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            }
            val wrote = writeDescriptorCompat(cbGatt, cccd, value)
            if (wrote) {
                val descOk = withTimeoutOrNull(if (enable) 3000L else 1000L) { deferred.await() }
                if (enable && descOk != true) {
                    appendLog(
                        macAddress,
                        PacketDirection.INFO,
                        "",
                        "CCCD write on ${BmsGattUuids.shortUuid(characteristic.uuid)} returned $descOk; proceeding anyway."
                    )
                }
            }
            descriptorWriteDeferred = null
            return true
        }

        private suspend fun negotiateProtocolOnChannel(
            cbGatt: BluetoothGatt,
            ch: BmsGattUuids.GattChannel,
            probeOrder: List<BmsProtocolType>
        ): BmsProtocolType? {
            for (proto in probeOrder) {
                if (isClosed || gatt !== cbGatt) return null
                when (proto) {
                    BmsProtocolType.JBD -> {
                        jbdAssembler.reset()
                        appendLog(macAddress, PacketDirection.INFO, "", "Probing JBD 0x03 (read-only)...")
                        val ok = sendAndWait(
                            cbGatt,
                            ch,
                            JbdBmsProtocol.REQ_BASIC_INFO,
                            BmsProtocolType.JBD,
                            JbdBmsProtocol.CMD_BASIC_INFO,
                            2000L
                        )
                        if (ok) return BmsProtocolType.JBD
                    }

                    BmsProtocolType.HUMSIENK_BMC -> {
                        bmcAssembler.reset()
                        appendLog(macAddress, PacketDirection.INFO, "", "Probing HumsiENK BMC 0x21 (read-only)...")
                        if (sendAndWait(
                                cbGatt,
                                ch,
                                HumsienkBmcProtocol.REQ_PACK_INFO,
                                BmsProtocolType.HUMSIENK_BMC,
                                HumsienkBmcProtocol.CMD_PACK_INFO,
                                2000L
                            )
                        ) {
                            return BmsProtocolType.HUMSIENK_BMC
                        }
                        if (isClosed || gatt !== cbGatt) return null
                        delay(120L)
                        bmcAssembler.reset()
                        appendLog(macAddress, PacketDirection.INFO, "", "Probing HumsiENK BMC 0x20 (read-only)...")
                        if (sendAndWait(
                                cbGatt,
                                ch,
                                HumsienkBmcProtocol.REQ_STATUS,
                                BmsProtocolType.HUMSIENK_BMC,
                                HumsienkBmcProtocol.CMD_STATUS,
                                2000L
                            )
                        ) {
                            return BmsProtocolType.HUMSIENK_BMC
                        }
                    }

                    BmsProtocolType.TDT -> {
                        val headOrder = buildList {
                            cachedTdtHead?.let { add(it) }
                            TdtBmsProtocol.CMD_HEADS.forEach { if (it !in this) add(it) }
                        }
                        for (head in headOrder) {
                            if (isClosed || gatt !== cbGatt) return null
                            tdtAssembler.reset()
                            val cmd = TdtBmsProtocol.buildCommand(head, TdtBmsProtocol.CMD_ANALOG)
                            appendLog(
                                macAddress,
                                PacketDirection.INFO,
                                "",
                                "Probing TDT (head=0x%02X) 0x8C (read-only)...".format(head.toInt() and 0xFF)
                            )
                            val ok = sendAndWait(
                                cbGatt,
                                ch,
                                cmd,
                                BmsProtocolType.TDT,
                                TdtBmsProtocol.CMD_ANALOG,
                                2000L
                            )
                            if (ok) {
                                activeTdtHead = head
                                return BmsProtocolType.TDT
                            }
                            delay(100L)
                        }
                    }

                    BmsProtocolType.DALY -> {
                        dalyAssembler.reset()
                        appendLog(macAddress, PacketDirection.INFO, "", "Probing Daly 0x90 (read-only)...")
                        val ok = sendAndWait(
                            cbGatt,
                            ch,
                            DalyBmsProtocol.buildCommand(DalyBmsProtocol.CMD_SOC),
                            BmsProtocolType.DALY,
                            DalyBmsProtocol.CMD_SOC,
                            2000L
                        )
                        if (ok) return BmsProtocolType.DALY
                    }

                    BmsProtocolType.AUTO -> Unit
                }
                delay(100L)
            }
            return null
        }

        private suspend fun executePollCycle(
            cbGatt: BluetoothGatt,
            ch: BmsGattUuids.GattChannel,
            proto: BmsProtocolType
        ) {
            var anySuccess = false
            when (proto) {
                BmsProtocolType.HUMSIENK_BMC -> {
                    bmcAssembler.reset()
                    if (sendAndWait(cbGatt, ch, HumsienkBmcProtocol.REQ_PACK_INFO, BmsProtocolType.HUMSIENK_BMC, HumsienkBmcProtocol.CMD_PACK_INFO, 2400L)) {
                        anySuccess = true
                    }
                    delay(150L)
                    if (sendAndWait(cbGatt, ch, HumsienkBmcProtocol.REQ_CELL_VOLTAGES, BmsProtocolType.HUMSIENK_BMC, HumsienkBmcProtocol.CMD_CELL_VOLTAGES, 2400L)) {
                        anySuccess = true
                    }
                    delay(150L)
                    if (sendAndWait(cbGatt, ch, HumsienkBmcProtocol.REQ_STATUS, BmsProtocolType.HUMSIENK_BMC, HumsienkBmcProtocol.CMD_STATUS, 2400L)) {
                        anySuccess = true
                    }
                }

                BmsProtocolType.TDT -> {
                    tdtAssembler.reset()
                    if (sendAndWait(cbGatt, ch, TdtBmsProtocol.buildCommand(activeTdtHead, TdtBmsProtocol.CMD_ANALOG), BmsProtocolType.TDT, TdtBmsProtocol.CMD_ANALOG, 2500L)) {
                        anySuccess = true
                    }
                    delay(150L)
                    if (sendAndWait(cbGatt, ch, TdtBmsProtocol.buildCommand(activeTdtHead, TdtBmsProtocol.CMD_WARNING), BmsProtocolType.TDT, TdtBmsProtocol.CMD_WARNING, 2500L)) {
                        anySuccess = true
                    }
                    if (!infoQueried) {
                        infoQueried = true
                        delay(150L)
                        sendAndWait(cbGatt, ch, TdtBmsProtocol.buildCommand(activeTdtHead, TdtBmsProtocol.CMD_VERSION), BmsProtocolType.TDT, TdtBmsProtocol.CMD_VERSION, 1400L)
                        delay(120L)
                        sendAndWait(cbGatt, ch, TdtBmsProtocol.buildCommand(activeTdtHead, TdtBmsProtocol.CMD_MODEL), BmsProtocolType.TDT, TdtBmsProtocol.CMD_MODEL, 1400L)
                    }
                }

                BmsProtocolType.JBD -> {
                    jbdAssembler.reset()
                    if (sendAndWait(cbGatt, ch, JbdBmsProtocol.REQ_BASIC_INFO, BmsProtocolType.JBD, JbdBmsProtocol.CMD_BASIC_INFO, 2500L)) {
                        anySuccess = true
                    }
                    delay(150L)
                    if (sendAndWait(cbGatt, ch, JbdBmsProtocol.REQ_CELL_VOLTAGES, BmsProtocolType.JBD, JbdBmsProtocol.CMD_CELL_VOLTAGES, 2500L)) {
                        anySuccess = true
                    }
                    if (!infoQueried) {
                        infoQueried = true
                        delay(150L)
                        sendAndWait(cbGatt, ch, JbdBmsProtocol.REQ_DEVICE_NAME, BmsProtocolType.JBD, JbdBmsProtocol.CMD_DEVICE_NAME, 1500L)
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
                        if (isClosed || gatt !== cbGatt) break
                        if (sendAndWait(cbGatt, ch, DalyBmsProtocol.buildCommand(cmd), BmsProtocolType.DALY, cmd, 1600L)) {
                            anySuccess = true
                        }
                        delay(120L)
                    }
                }

                BmsProtocolType.AUTO -> Unit
            }

            if (anySuccess && !isClosed && gatt === cbGatt) {
                val snapshot = currentTelemetry.copy(timestampMs = System.currentTimeMillis())
                currentTelemetry = snapshot
                val summary = buildString {
                    append("Decoded: ")
                    snapshot.packVoltage?.let { append("%.2fV ".format(it)) }
                    snapshot.current?.let { append("%+.2fA ".format(it)) }
                    snapshot.socPercent?.let { append("%.0f%% ".format(it)) }
                    if (snapshot.cellVoltages.isNotEmpty()) {
                        append("cells=${snapshot.cellVoltages.joinToString(",") { "%.3f".format(it) }} ")
                    }
                    if (snapshot.temperaturesC.isNotEmpty()) {
                        append("temps=${snapshot.temperaturesC.joinToString(",") { "%.1fC".format(it) }}")
                    }
                }.trim()
                appendLog(macAddress, PacketDirection.INFO, "", summary)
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
            cbGatt: BluetoothGatt,
            ch: BmsGattUuids.GattChannel,
            payload: ByteArray,
            protocol: BmsProtocolType,
            expectedCmd: Byte,
            timeoutMs: Long
        ): Boolean {
            if (isClosed || gatt !== cbGatt) return false
            // Always start each read-only request with a clean frame buffer so stale trailing bytes
            // from an earlier response or timeout can never shift/corrupt the next binary frame.
            when (protocol) {
                BmsProtocolType.TDT -> tdtAssembler.reset()
                BmsProtocolType.JBD -> jbdAssembler.reset()
                BmsProtocolType.HUMSIENK_BMC -> bmcAssembler.reset()
                BmsProtocolType.DALY -> dalyAssembler.reset()
                BmsProtocolType.AUTO -> Unit
            }

            val signal = CompletableDeferred<Boolean>()
            expectedProtocolForSignal = protocol
            expectedCmdByte = expectedCmd
            pendingFrameSignal = signal

            appendLog(
                macAddress,
                PacketDirection.TX,
                payload.toHexString(),
                "${protocol.shortLabel} RO cmd 0x%02X".format(expectedCmd.toInt() and 0xFF)
            )
            val wrote = writeReadOnlyCharacteristicAndWait(cbGatt, ch.txCharacteristic, payload)
            if (!wrote) {
                appendLog(
                    macAddress,
                    PacketDirection.ERROR,
                    "",
                    "GATT write failed for cmd 0x%02X".format(expectedCmd.toInt() and 0xFF)
                )
                if (pendingFrameSignal === signal) pendingFrameSignal = null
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
                BmsProtocolType.HUMSIENK_BMC -> {
                    val frames = bmcAssembler.append(chunk)
                    for (frame in frames) {
                        if (!frame.checksumValid) continue
                        when (frame.cmd) {
                            HumsienkBmcProtocol.CMD_STATUS -> {
                                currentTelemetry = HumsienkBmcProtocol.parseStatusPayload(frame.payload, currentTelemetry)
                            }
                            HumsienkBmcProtocol.CMD_PACK_INFO -> {
                                currentTelemetry = HumsienkBmcProtocol.parsePackInfoPayload(frame.payload, currentTelemetry)
                            }
                            HumsienkBmcProtocol.CMD_CELL_VOLTAGES -> {
                                currentTelemetry = HumsienkBmcProtocol.parseCellVoltagesPayload(frame.payload, currentTelemetry)
                            }
                        }
                        if (expectedCmdByte == null || expectedCmdByte == frame.cmd) {
                            pendingFrameSignal?.complete(true)
                        }
                    }
                }

                BmsProtocolType.TDT -> {
                    val frames = tdtAssembler.append(chunk)
                    for (frame in frames) {
                        val beforeVoltage = currentTelemetry.packVoltage
                        val beforeCells = currentTelemetry.cellVoltages.size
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
                            appendLog(
                                macAddress,
                                PacketDirection.INFO,
                                "",
                                "TDT cmd 0x%02X accepted with firmware CRC quirk".format(frame.cmd.toInt() and 0xFF)
                            )
                        }
                        val validMatch = activeProtocol == BmsProtocolType.TDT ||
                            frame.crcValid ||
                            currentTelemetry.packVoltage != beforeVoltage ||
                            currentTelemetry.cellVoltages.size != beforeCells
                        if (validMatch && (expectedCmdByte == null || expectedCmdByte == frame.cmd)) {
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

        /**
         * Strictly enforces [ReadOnlyCommandGuard] before writing any bytes to the BMS TX
         * characteristic, and serializes GATT writes by awaiting onCharacteristicWrite.
         */
        @SuppressLint("MissingPermission")
        @Suppress("DEPRECATION")
        private suspend fun writeReadOnlyCharacteristicAndWait(
            cbGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            bytes: ByteArray
        ): Boolean {
            // HARD READ-ONLY GATE: refuse any non-telemetry-query frame unconditionally.
            if (!ReadOnlyCommandGuard.isAllowedReadOnlyQuery(bytes)) {
                appendLog(
                    macAddress,
                    PacketDirection.ERROR,
                    bytes.toHexString(),
                    "BLOCKED: Non-read-only command rejected by ReadOnlyCommandGuard"
                )
                return false
            }

            val supportsNoResp = (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
            val supportsDefault = (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0

            val writeTypes = buildList {
                if (supportsNoResp) add(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                if (supportsDefault) add(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                if (isEmpty()) add(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
            }

            for (writeType in writeTypes) {
                val deferred = CompletableDeferred<Boolean>()
                characteristicWriteDeferred = deferred
                val queued = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        cbGatt.writeCharacteristic(characteristic, bytes, writeType) == BluetoothGatt.GATT_SUCCESS
                    } else {
                        characteristic.writeType = writeType
                        characteristic.value = bytes
                        cbGatt.writeCharacteristic(characteristic)
                    }
                } catch (_: Throwable) {
                    false
                }
                if (queued) {
                    // Wait for Android BLE stack's onCharacteristicWrite completion callback
                    withTimeoutOrNull(1200L) { deferred.await() }
                    characteristicWriteDeferred = null
                    delay(35L)
                    return true
                }
                characteristicWriteDeferred = null
            }
            return false
        }

        @SuppressLint("MissingPermission")
        @Suppress("DEPRECATION")
        private fun writeDescriptorCompat(
            cbGatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            bytes: ByteArray
        ): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    cbGatt.writeDescriptor(descriptor, bytes) == BluetoothGatt.GATT_SUCCESS
                } else {
                    descriptor.value = bytes
                    cbGatt.writeDescriptor(descriptor)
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
