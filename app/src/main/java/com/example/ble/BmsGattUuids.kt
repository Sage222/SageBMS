package com.example.ble

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import com.example.model.BmsProtocolType
import java.util.UUID

/**
 * BLE GATT UUIDs and device identification rules derived from patman15/BMS_BLE-HA (aiobmsble)
 * for HumsiENK (TDT / HS*), JBD / Xiaoxiang, and Daly LiFePO4 Battery Management Systems.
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

    // HumsiENK HS30A3 manufacturer ID from patman15/aiobmsble #65
    const val HUMSIENK_MANUFACTURER_ID = 0xC213

    private val KNOWN_BMS_SERVICES = setOf(SVC_FFF0, SVC_FF00, SVC_0001, SVC_FFE0)

    private val BMS_NAME_PREFIXES = listOf(
        "HS", "HUMSIENK", "TDT", "WC-", "WATTCYCLE", "DL-", "DALY", "JBD", "XIAOXIANG", "SP", "BMS", "LFP"
    )

    data class GattChannel(
        val serviceUuid: UUID,
        val rxCharacteristic: BluetoothGattCharacteristic,
        val txCharacteristic: BluetoothGattCharacteristic,
        val suggestedProtocol: BmsProtocolType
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
            upper.startsWith("HS") || upper.contains("HUMSIENK") || upper.startsWith("TDT") || upper.startsWith("WC-") || hasHumsienkMfg ->
                BmsProtocolType.TDT
            upper.startsWith("DL-") || upper.contains("DALY") -> BmsProtocolType.DALY
            upper.startsWith("JBD") || upper.contains("XIAOXIANG") -> BmsProtocolType.JBD
            has0001 || hasFff0 -> BmsProtocolType.TDT
            hasFf00 -> BmsProtocolType.JBD
            hasFfe0 -> BmsProtocolType.AUTO
            else -> BmsProtocolType.AUTO
        }
        return likelyBms to hint
    }

    /**
     * Resolves the best TX (write) and RX (notify) characteristics from discovered GATT services,
     * honoring user protocol preference when multiple BMS services coexist (e.g., HS30A3 exposes both 0xFF00 and 0x0001).
     */
    fun resolveChannel(gatt: BluetoothGatt, preference: BmsProtocolType): GattChannel? {
        val candidates = mutableListOf<GattChannel>()

        gatt.getService(SVC_FFF0)?.let { svc ->
            val rx = svc.getCharacteristic(CHR_FFF1)
            val tx = svc.getCharacteristic(CHR_FFF2)
            if (rx != null && tx != null) {
                val hint = if (preference == BmsProtocolType.DALY) BmsProtocolType.DALY else BmsProtocolType.TDT
                candidates.add(GattChannel(SVC_FFF0, rx, tx, hint))
            }
        }

        gatt.getService(SVC_0001)?.let { svc ->
            val tx = svc.getCharacteristic(CHR_0002)
            val rx = svc.getCharacteristic(CHR_0003)
            if (rx != null && tx != null) {
                candidates.add(GattChannel(SVC_0001, rx, tx, BmsProtocolType.TDT))
            }
        }

        gatt.getService(SVC_FF00)?.let { svc ->
            val rx = svc.getCharacteristic(CHR_FF01)
            val tx = svc.getCharacteristic(CHR_FF02)
            if (rx != null && tx != null) {
                candidates.add(GattChannel(SVC_FF00, rx, tx, BmsProtocolType.JBD))
            }
        }

        gatt.getService(SVC_FFE0)?.let { svc ->
            val c1 = svc.getCharacteristic(CHR_FFE1)
            val c2 = svc.getCharacteristic(CHR_FFE2)
            if (c1 != null && c2 != null) {
                candidates.add(GattChannel(SVC_FFE0, c1, c2, BmsProtocolType.TDT))
            } else if (c1 != null && isWritable(c1) && isNotifiable(c1)) {
                candidates.add(GattChannel(SVC_FFE0, c1, c1, BmsProtocolType.TDT))
            }
        }

        if (candidates.isNotEmpty()) {
            return when (preference) {
                BmsProtocolType.JBD -> candidates.firstOrNull { it.serviceUuid == SVC_FF00 } ?: candidates.first()
                BmsProtocolType.DALY -> candidates.firstOrNull { it.serviceUuid == SVC_FFF0 } ?: candidates.first()
                BmsProtocolType.TDT -> candidates.firstOrNull { it.serviceUuid == SVC_FFF0 || it.serviceUuid == SVC_0001 }
                    ?: candidates.first()
                BmsProtocolType.AUTO -> candidates.first()
            }
        }

        // Generic fallback: find any non-standard service with a notify and a write characteristic
        for (service in gatt.services) {
            val short = shortUuid(service.uuid)
            if (short == "0x1800" || short == "0x1801" || short == "0x180A") continue
            val chars = service.characteristics
            val notifyChar = chars.firstOrNull { isNotifiable(it) }
            val writeChar = chars.firstOrNull { isWritable(it) && it.uuid != notifyChar?.uuid }
                ?: chars.firstOrNull { isWritable(it) }
            if (notifyChar != null && writeChar != null) {
                return GattChannel(service.uuid, notifyChar, writeChar, BmsProtocolType.AUTO)
            }
        }
        return null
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
