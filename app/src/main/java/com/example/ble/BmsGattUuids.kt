package com.example.ble

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import com.example.model.BmsProtocolType
import java.util.UUID

/**
 * BLE GATT UUIDs and device identification rules derived from patman15/BMS_BLE-HA (aiobmsble)
 * for HumsiENK (HS*, BMC, TDT), JBD / Xiaoxiang, and Daly LiFePO4 Battery Management Systems.
 */
object BmsGattUuids {

    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // TDT BMS & Daly primary service (0xFFF0 -> RX 0xFFF1, TX 0xFFF2)
    val SVC_FFF0: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
    val CHR_FFF1: UUID = UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
    val CHR_FFF2: UUID = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")

    // JBD / Xiaoxiang BMS service (0xFF00 -> RX 0xFF01, TX 0xFF02)
    val SVC_FF00: UUID = UUID.fromString("0000ff00-0000-1000-8000-00805f9b34fb")
    val CHR_FF01: UUID = UUID.fromString("0000ff01-0000-1000-8000-00805f9b34fb")
    val CHR_FF02: UUID = UUID.fromString("0000ff02-0000-1000-8000-00805f9b34fb")

    // HumsiENK HS* BMC / TDT alternate service (0x0001 -> TX 0x0002, RX 0x0003)
    val SVC_0001: UUID = UUID.fromString("00000001-0000-1000-8000-00805f9b34fb")
    val CHR_0002: UUID = UUID.fromString("00000002-0000-1000-8000-00805f9b34fb")
    val CHR_0003: UUID = UUID.fromString("00000003-0000-1000-8000-00805f9b34fb")

    // Generic transparent serial UART service (0xFFE0 -> 0xFFE1 / 0xFFE2)
    val SVC_FFE0: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
    val CHR_FFE1: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
    val CHR_FFE2: UUID = UUID.fromString("0000ffe2-0000-1000-8000-00805f9b34fb")

    // HumsiENK HS30A3 / HS4D01 manufacturer ID from patman15/aiobmsble #65
    const val HUMSIENK_MANUFACTURER_ID = 0xC213

    private val KNOWN_BMS_SERVICES = setOf(SVC_FFF0, SVC_FF00, SVC_0001, SVC_FFE0)

    private val BMS_NAME_PREFIXES = listOf(
        "HS", "HUMSIENK", "TDT", "WC-", "WATTCYCLE", "DL-", "DALY", "JBD", "XIAOXIANG", "SP", "BMS", "LFP"
    )

    data class GattChannel(
        val serviceUuid: UUID,
        val rxCharacteristic: BluetoothGattCharacteristic,
        val txCharacteristic: BluetoothGattCharacteristic,
        val probeOrder: List<BmsProtocolType>
    )

    fun shortUuid(uuid: UUID): String {
        val str = uuid.toString().lowercase()
        return if (str.startsWith("0000") && str.endsWith("-0000-1000-8000-00805f9b34fb")) {
            "0x${str.substring(4, 8).uppercase()}"
        } else {
            str.take(8).uppercase()
        }
    }

    fun classifyAdvertisedDevice(
        name: String,
        serviceUuids: List<UUID>,
        manufacturerIds: List<Int>
    ): Pair<Boolean, BmsProtocolType> {
        val upper = name.uppercase()
        val hasHumsienkMfg = manufacturerIds.contains(HUMSIENK_MANUFACTURER_ID)
        val hasFff0 = serviceUuids.contains(SVC_FFF0)
        val hasFf00 = serviceUuids.contains(SVC_FF00)
        val has0001 = serviceUuids.contains(SVC_0001)
        val hasFfe0 = serviceUuids.contains(SVC_FFE0)

        val likelyByName = BMS_NAME_PREFIXES.any { upper.startsWith(it) } ||
            upper.contains("HUMSIENK") || upper.contains("BMS") || upper.contains("LIFEPO")
        val likelyByService = serviceUuids.any { it in KNOWN_BMS_SERVICES }
        val likelyBms = hasHumsienkMfg || likelyByName || likelyByService

        val hint = when {
            hasFf00 && !has0001 && !hasFff0 -> BmsProtocolType.JBD
            has0001 && (upper.startsWith("HS") || hasHumsienkMfg) -> BmsProtocolType.HUMSIENK_BMC
            upper.startsWith("HS") || upper.contains("HUMSIENK") || hasHumsienkMfg -> BmsProtocolType.AUTO
            upper.startsWith("TDT") || upper.startsWith("WC-") -> BmsProtocolType.TDT
            upper.startsWith("DL-") || upper.contains("DALY") -> BmsProtocolType.DALY
            upper.startsWith("JBD") || upper.contains("XIAOXIANG") -> BmsProtocolType.JBD
            hasFff0 -> BmsProtocolType.TDT
            hasFfe0 -> BmsProtocolType.AUTO
            else -> BmsProtocolType.AUTO
        }
        return likelyBms to hint
    }

    /**
     * Returns ALL compatible notify/write GATT channels on the peripheral in priority order.
     * Essential for HumsiENK HS* packs (like HS30A3 / HS4D01) that expose BOTH 0xFF00 and 0x0001!
     */
    fun resolveAllChannels(gatt: BluetoothGatt, preference: BmsProtocolType): List<GattChannel> {
        val channels = mutableListOf<GattChannel>()

        // 1. Service 0xFF00 (JBD / Xiaoxiang — also advertised on HS30A3 / HS4D01)
        gatt.getService(SVC_FF00)?.let { svc ->
            val rx = svc.getCharacteristic(CHR_FF01)
            val tx = svc.getCharacteristic(CHR_FF02)
            if (rx != null && tx != null) {
                channels.add(
                    GattChannel(
                        serviceUuid = SVC_FF00,
                        rxCharacteristic = rx,
                        txCharacteristic = tx,
                        probeOrder = listOf(BmsProtocolType.JBD, BmsProtocolType.HUMSIENK_BMC, BmsProtocolType.TDT)
                    )
                )
            }
        }

        // 2. Service 0x0001 (HumsiENK HS* BMC / TDT bridge: TX 0x0002, RX 0x0003)
        gatt.getService(SVC_0001)?.let { svc ->
            val tx = svc.getCharacteristic(CHR_0002)
            val rx = svc.getCharacteristic(CHR_0003)
            if (rx != null && tx != null) {
                channels.add(
                    GattChannel(
                        serviceUuid = SVC_0001,
                        rxCharacteristic = rx,
                        txCharacteristic = tx,
                        probeOrder = listOf(BmsProtocolType.HUMSIENK_BMC, BmsProtocolType.JBD, BmsProtocolType.TDT)
                    )
                )
            }
        }

        // 3. Service 0xFFF0 (TDT BMS / Daly: RX 0xFFF1, TX 0xFFF2)
        gatt.getService(SVC_FFF0)?.let { svc ->
            val rx = svc.getCharacteristic(CHR_FFF1)
            val tx = svc.getCharacteristic(CHR_FFF2)
            if (rx != null && tx != null) {
                channels.add(
                    GattChannel(
                        serviceUuid = SVC_FFF0,
                        rxCharacteristic = rx,
                        txCharacteristic = tx,
                        probeOrder = listOf(
                            BmsProtocolType.TDT,
                            BmsProtocolType.DALY,
                            BmsProtocolType.HUMSIENK_BMC,
                            BmsProtocolType.JBD
                        )
                    )
                )
            }
        }

        // 4. Service 0xFFE0 (Generic UART bridge)
        gatt.getService(SVC_FFE0)?.let { svc ->
            val c1 = svc.getCharacteristic(CHR_FFE1)
            val c2 = svc.getCharacteristic(CHR_FFE2)
            if (c1 != null && c2 != null) {
                channels.add(
                    GattChannel(
                        serviceUuid = SVC_FFE0,
                        rxCharacteristic = c1,
                        txCharacteristic = c2,
                        probeOrder = listOf(BmsProtocolType.TDT, BmsProtocolType.JBD, BmsProtocolType.HUMSIENK_BMC, BmsProtocolType.DALY)
                    )
                )
            } else if (c1 != null && isWritable(c1) && isNotifiable(c1)) {
                channels.add(
                    GattChannel(
                        serviceUuid = SVC_FFE0,
                        rxCharacteristic = c1,
                        txCharacteristic = c1,
                        probeOrder = listOf(BmsProtocolType.TDT, BmsProtocolType.JBD, BmsProtocolType.HUMSIENK_BMC, BmsProtocolType.DALY)
                    )
                )
            }
        }

        // Generic fallback if none of the standard BMS services matched
        if (channels.isEmpty()) {
            for (service in gatt.services) {
                val short = shortUuid(service.uuid)
                if (short == "0x1800" || short == "0x1801" || short == "0x180A") continue
                val chars = service.characteristics
                val notifyChar = chars.firstOrNull { isNotifiable(it) }
                val writeChar = chars.firstOrNull { isWritable(it) && it.uuid != notifyChar?.uuid }
                    ?: chars.firstOrNull { isWritable(it) }
                if (notifyChar != null && writeChar != null) {
                    channels.add(
                        GattChannel(
                            serviceUuid = service.uuid,
                            rxCharacteristic = notifyChar,
                            txCharacteristic = writeChar,
                            probeOrder = listOf(BmsProtocolType.HUMSIENK_BMC, BmsProtocolType.JBD, BmsProtocolType.TDT, BmsProtocolType.DALY)
                        )
                    )
                }
            }
        }

        // Prioritize the channel matching the user's explicit protocol override if set
        return when (preference) {
            BmsProtocolType.JBD -> channels.sortedBy { if (it.serviceUuid == SVC_FF00) 0 else 1 }
            BmsProtocolType.HUMSIENK_BMC -> channels.sortedBy { if (it.serviceUuid == SVC_0001) 0 else 1 }
            BmsProtocolType.TDT -> channels.sortedBy {
                when (it.serviceUuid) {
                    SVC_FFF0 -> 0
                    SVC_0001 -> 1
                    else -> 2
                }
            }
            BmsProtocolType.DALY -> channels.sortedBy { if (it.serviceUuid == SVC_FFF0) 0 else 1 }
            BmsProtocolType.AUTO -> channels
        }
    }

    fun isNotifiable(c: BluetoothGattCharacteristic): Boolean {
        val props = c.properties
        return (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ||
            (props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
    }

    fun isWritable(c: BluetoothGattCharacteristic): Boolean {
        val props = c.properties
        return (props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ||
            (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
    }
}
