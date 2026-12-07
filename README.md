# SageBMS

**SageBMS** is a native Android Bluetooth Low Energy (BLE) Battery Management System (BMS) monitoring application engineered for **HumsiENK LiFePO4** batteries and compatible smart lithium packs. Its binary protocol engine is modeled directly on [patman15/BMS_BLE-HA](https://github.com/patman15/BMS_BLE-HA) and [patman15/aiobmsble](https://github.com/patman15/aiobmsble).

SageBMS connects directly to real BLE BMS hardware in **strictly read-only mode** with **no demo data, no simulated telemetry, no cloud account requirements, and no internet dependency**—making it suitable for off-grid solar systems, RVs, camper vans, boats, and backup battery banks.

---

## Download APK

- **Project Root APK:** [SageBMS.apk](./SageBMS.apk)
- **Releases Folder APK:** [releases/SageBMS.apk](./releases/SageBMS.apk)

### Installing on Android
1. Download [SageBMS.apk](./SageBMS.apk) to your Android device (Android 7.0 / API 24 or newer).
2. Open the downloaded `.apk` file and approve installation from your browser or file manager if prompted.
3. Launch **SageBMS**, grant **Nearby Devices** (Bluetooth Scan & Connect) permission, and ensure Bluetooth is enabled.

---

## Key Capabilities

- **Strictly Read-Only Telemetry (Hardware Safe):** Every outgoing BLE packet passes through `ReadOnlyCommandGuard`, an allowlist that permits only zero-payload telemetry queries. SageBMS cannot toggle MOSFETs, alter protection thresholds, reset cycle counters, or send any BMS configuration/write opcodes.
- **Independent Multi-Battery BLE Connections:** Connect and disconnect from each saved BMS individually—or use **Connect All** / **Disconnect All** to manage an entire 4-battery bank. Multi-battery connects are automatically staggered (800 ms spacing) with automatic transient GATT retry backoff (`147`/`133`/`8`/`19`/`22`/`62`) and clean post-connect settle delays to avoid Android BLE MTU collisions.
- **Custom Battery Naming:** Assign, edit, and persist custom names (e.g., `Bank 1 - Front Left`, `House Battery #3`) mapped permanently to each battery's Bluetooth MAC address in Room.
- **Live Bank Aggregation (Parallel & Series):** Computes real-time combined totals across all currently connected live batteries:
  - **Parallel (`1P / 4P`):** Sums current (A), power (W), remaining capacity (Ah), and design capacity (Ah); averages pack voltage (V) and SoC (%).
  - **Series (`4S`):** Sums pack voltage (V) and total power (W); averages current (A) and SoC (%); tracks minimum remaining capacity (Ah).
- **Complete Cell-Level & Pack Telemetry:** Captures every sensor and register exposed by the BMS including individual cell voltages (`0.001 V` precision), min/max/average cell voltage, millivolt cell delta (`Δ mV`), per-cell balancing status, all temperature sensors (°C / °F), charge/discharge MOSFET states, heater state, operating mode, cycle count, SoC, SoH, capacity, runtime/charge ETA, and decoded protection & warning bitmasks.
- **Multi-Service & Multi-Protocol Auto-Negotiation + Manual Override:** Automatically probes across **all** discovered BMS GATT services (`0xFF00`, `0x0001`, `0xFFF0`, `0xFFE0`) and protocols (**JBD / Xiaoxiang**, **HumsiENK BMC `0xAA`**, **TDT / HumsiENK `0x7E`/`0x1E`**, and **Daly**), with per-battery manual override in diagnostics.
- **Local Telemetry History & CSV Export:** Automatically records live polled readings into a local SQLite Room database (up to 1,500 samples per battery) with interactive trend sparklines (`Voltage`, `Current`, `SoC`, `Cell Δ`) and one-tap **CSV export** via the Android Share Sheet.
- **Built-In Raw BLE Packet Inspector:** Inspect discovered GATT services/characteristics (including R/W/WNR/N/I flags) and live timestamped `TX` / `RX` hex frames directly inside each battery's detail view (auto-expands on connection error).

---

## Supported BMS Protocols & GATT Profiles

SageBMS implements real binary protocol framing and checksum verification derived from `patman15/aiobmsble`:

| Protocol | Typical Hardware / Broadcast Names | GATT Service | RX (Notify) | TX (Write) | Read-Only Commands Polled | Checksum / Integrity |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **JBD / Xiaoxiang** (`jbd_bms`) | HumsiENK `HS*` (`HS30A3`, `HS4D01`), JBD / Jiabaida / Xiaoxiang (`JBD*`, `xiaoxiang*`) | `0xFF00` | `0xFF01` | `0xFF02` | `0x03` (Basic Info), `0x04` (Cell Voltages), `0x05` (Device Name) | 16-bit two's complement `(0x10000 - sum) & 0xFFFF` |
| **HumsiENK BMC (`0xAA`)** | HumsiENK `HS*` dual-service packs (`0x0001` / Manufacturer ID `0xC213`) | `0x0001` | `0x0003` | `0x0002` | `0x20` (MOSFETs/Heater/Status/Balance), `0x21` (Pack Info/Temps), `0x22` (Cell Voltages) | 16-bit additive sum `sum & 0xFFFF` |
| **TDT / HumsiENK** (`tdt_bms`) | HumsiENK (`HS*`, `HumsiENK`), TDT, WattCycle (`WC-*`), Manufacturer ID `0xC213` | `0xFFF0` or `0x0001` (or `0xFFE0`) | `0xFFF1` or `0x0003` | `0xFFF2` or `0x0002` | `0x8C` (Analog), `0x8D` (Warning/Status/Balance), `0x92` (Version), `0x93` (Model) | CRC-16/MODBUS (poly `0xA001`, init `0xFFFF`) with firmware-quirk tolerance |
| **Daly Smart BMS** (`daly_bms`) | Daly (`DL-*`, `DALY*`) | `0xFFF0` | `0xFFF1` | `0xFFF2` | `0x90` (SoC/V/I), `0x93` (MOS/Cycles/Ah), `0x94` (Info), `0x95` (Cells), `0x96` (Temps), `0x97` (Balance), `0x98` (Faults) | 8-bit additive checksum `sum & 0xFF` |

### TDT / HumsiENK Protocol Details (`TdtBmsProtocol.kt`)
- **Command Frame Layout:**
  ```text
  [HEAD (0x7E or 0x1E)] [0x00] [0x01] [0x03] [0x00] [CMD] [LEN_H] [LEN_L] [DATA...] [CRC_LO] [CRC_HI] [0x0D]
  ```
- **Head Auto-Probing:** Probes `0x7E` first, then `0x1E` (matching `aiobmsble` `_CMD_HEADS`), and caches the responding head byte in Room for instant future reconnects.
- **`0x8C` Analog Frame Decoding:**
  - Dynamic cell count `n` at payload offset `0`, followed by `n` big-endian 16-bit cell voltages (`mV / 1000.0`).
  - Dynamic temperature sensor count `t` at `1 + 2n`, followed by `t` 16-bit temperatures (`(raw - 2730) / 10.0 °C`).
  - Pack summary block after temperatures:
    - **Current (offset `+0`):** Bit 15 (`0x8000`) = sign (`1` = discharging, `0` = charging), Bit 14 (`0x4000`) = resolution (`1` = `0.1 A`, `0` = `1 A`), Bits 0–13 (`0x3FFF`) = magnitude.
    - **Pack Voltage (`+2`):** `raw / 100.0` V.
    - **Remaining Capacity (`+4`):** `raw / 10.0` Ah.
    - **Full Capacity (`+6`):** `raw / 10.0` Ah.
    - **Cycles (`+8`):** 16-bit unsigned cycle count.
    - **Design Capacity (`+10`):** `raw / 10.0` Ah.
    - **SoC (`+12`) & SoH (`+14`):** Percentage (`0–100%`, auto-scaled if firmware reports tenths).
    - **Extended trailing fields (when present):** Accumulated capacity (`4B / 10.0 Ah`), remaining time (`4B min`), sleep time (`2B min`).
- **`0x8D` Warning & Status Frame Decoding:**
  - Per-cell voltage state bytes, temperature state bytes, operating mode, 16-bit protection bitmask (`Status 1` & `Status 2`), MOSFET byte (`0x02` = Charge MOSFET, `0x04` = Discharge MOSFET, `0x08` = Heater), 16-bit warning flags, and per-cell balancing bitmap (`ceil(n / 8)` bytes, bit `i` of byte `k` maps to cell `8k + i + 1`).

---

## Captured Telemetry Data Points

| Category | Metrics Captured |
| :--- | :--- |
| **Pack Electrical** | Pack Voltage (`V`), Signed Current (`A`), Power (`W`), Charge State (`Charging` / `Discharging` / `Standby`), Remaining Time / Charge ETA |
| **Capacity & Health** | State of Charge (`SoC %`), State of Health (`SoH %`), Remaining Capacity (`Ah`), Remaining Energy (`Wh`), Full Capacity (`Ah`), Design Capacity (`Ah`), Accumulated Capacity (`Ah`), Cycle Count |
| **Cell Telemetry** | Cell Count (`4S`, `8S`, `16S`, etc.), Every Individual Cell Voltage (`0.001 V`), Min Cell (`V` & index), Max Cell (`V` & index), Average Cell (`V`), Cell Voltage Spread (`Δ mV`), Per-Cell Balancing State, Per-Cell Fault State |
| **Thermal** | All Reported Temperature Sensors (Cell probes, Ambient/PCB, MOSFET) in `°C` or `°F` |
| **Control & Safety** | Charge MOSFET (`ON`/`OFF`), Discharge MOSFET (`ON`/`OFF`), Active Balancer Status & Cell List, Heater Status, BMS Operating Mode, Decoded Protection Faults, Decoded Warning Flags, Raw Status Register Hex |
| **Device Metadata** | Custom User Name, BLE Broadcast Name, Bluetooth MAC Address, Active Protocol, Firmware / Software Version, Hardware / Model String, Production Date (JBD), Negotiated MTU, Discovered GATT Services |

---

## User Guide

### 1. Discovering & Naming Your Batteries
1. Open the **BLE Scan** tab (or tap the **+** button on the **Batteries** tab).
2. Tap **Scan for BMS**. Likely BMS broadcasts (`HS*`, `HumsiENK`, `TDT`, `JBD`, `DL-*`, or services `0xFFF0`/`0xFF00`/`0x0001`) are automatically prioritized at the top with signal strength (`dBm`) and a protocol badge.
   - *Tip:* If a battery advertises an unusual name, toggle **Show all BLE devices** to inspect every nearby BLE peripheral.
3. Tap **Name & Connect** (or **Save**) on each battery and assign a custom name (e.g., `HumsiENK #1 - Left`, `HumsiENK #2 - Center`).
4. Repeat for all 4 batteries. You can rename any battery at any time via the pencil icon on its bank card or detail screen.

### 2. Managing Multiple Connections
- **Individual Control:** Use the **Connect** / **Disconnect** button directly on each battery's card or inside its detail screen.
- **Bank Control:** Use **Connect All** or **Disconnect All** at the top of the **Batteries** tab.
- **Manual Refresh:** Tap the refresh icon in a battery's detail screen to trigger an immediate poll cycle outside the scheduled interval.

### 3. Configuring Bank Settings
Open the **Settings** tab to configure:
- **Battery Bank Wiring Topology:** Choose **Parallel (`1P / 4P`)** or **Series (`4S`)** for accurate Live Bank Totals.
- **BLE Polling Interval:** Select `2s`, `5s`, `10s`, or `30s`.
- **Temperature Unit:** Switch between `°C` and `°F`.
- **Auto-Record Live Telemetry:** Toggle local Room history recording on/off or clear recorded history while keeping saved batteries and custom names.

### 4. Exporting Telemetry CSV
1. Open a battery's detail screen and scroll to **Captured Telemetry History**.
2. Tap the **Share / Export** icon to export all locally captured readings as a standard CSV file.

#### CSV Column Schema
```csv
timestamp,voltage_v,current_a,power_w,soc_pct,soh_pct,remaining_ah,min_cell_mv,max_cell_mv,delta_mv,avg_temp_c,problem_code,cell_voltages_v
```
- `cell_voltages_v` contains semicolon-separated cell voltages in volts (e.g., `"3.320;3.325;3.318;3.322"`).

---

## Android Permissions & Privacy

SageBMS follows least-privilege Bluetooth permissions and operates 100% offline:

| Android Version | Permissions Requested | Purpose |
| :--- | :--- | :--- |
| **Android 12+ (API 31–36)** | `BLUETOOTH_SCAN` (`neverForLocation`), `BLUETOOTH_CONNECT` | Discovering nearby BLE BMS units and opening GATT connections without requiring GPS/Location permission |
| **Android 7–11 (API 24–30)** | `BLUETOOTH`, `BLUETOOTH_ADMIN`, `ACCESS_FINE_LOCATION` (`maxSdkVersion="30"`) | Required by legacy Android BLE scanning APIs |

- **No Internet Permission:** The app does not declare `INTERNET` and transmits zero data off your device.

---

## Architecture & Project Structure

Built with **Kotlin**, **Jetpack Compose (Material 3)**, **MVVM + `StateFlow`**, **Room (KSP)**, **Jetpack DataStore**, and **Android BLE GATT APIs**:

```text
app/src/main/java/com/example/
├── MainActivity.kt                      # Edge-to-edge activity, runtime BLE permissions, adaptive NavBar/NavRail
├── model/
│   └── BmsModels.kt                     # Domain models (BmsTelemetry, BatterySessionState, DiscoveredBleDevice, enums)
├── ble/
│   ├── BmsGattUuids.kt                  # Multi-service GATT resolver (0xFF00/0x0001/0xFFF0/0xFFE0) & device classifier
│   ├── BmsBleScanner.kt                 # BluetoothLeScanner wrapper with low-latency scan & RSSI sorting
│   ├── BmsConnectionManager.kt          # Multi-battery GATT client manager, retry backoff, serialized I/O & polling
│   └── protocol/
│       ├── ReadOnlyCommandGuard.kt      # Hard allowlist rejecting any non-read-only BLE TX payload
│       ├── CrcUtils.kt                  # CRC-16/MODBUS, JBD checksum, Daly checksum, endianness helpers
│       ├── HumsienkBmcProtocol.kt       # HumsiENK BMC (0xAA: 0x20, 0x21, 0x22) read-only assembler & decoder
│       ├── TdtBmsProtocol.kt            # TDT / HumsiENK (0x8C, 0x8D, 0x92, 0x93) read-only assembler & decoder
│       ├── JbdBmsProtocol.kt            # JBD / Xiaoxiang (0x03, 0x04, 0x05) read-only assembler & decoder
│       └── DalyBmsProtocol.kt           # Daly (0x90–0x98) read-only assembler & decoder
├── data/
│   ├── local/
│   │   ├── BmsDatabase.kt               # Room entities & DAOs (saved_batteries, telemetry_samples)
│   │   └── PreferencesRepository.kt     # DataStore user preferences
│   └── repository/
│       └── BmsRepository.kt             # Unified repository & CSV export builder
└── ui/
    ├── BmsViewModel.kt                  # ViewModel combining BLE sessions, scanner, Room, and bank aggregation
    ├── theme/                           # Precision dark/light M3 theme + bundled Space Grotesk, Inter, JetBrains Mono
    ├── components/
    │   └── TelemetryComponents.kt       # SoC radial gauge, cell voltage bar chart, live sparkline, rename dialog
    └── screens/
        ├── BankOverviewScreen.kt        # Multi-battery bank totals & individual connect/disconnect cards
        ├── BleScannerScreen.kt          # Live BLE scanner & naming flow
        ├── BatteryDetailScreen.kt       # Complete telemetry view, history chart, CSV export, raw BLE packet inspector
        └── SettingsScreen.kt            # Topology, polling interval, temperature unit, protocol reference

app/src/test/java/com/example/
└── BmsProtocolTest.kt                   # Unit tests verifying TDT, JBD, and Daly CRC/framing/decoding
```

---

## Building & Testing

### Requirements
- Android SDK 36 (`minSdk = 24`, `targetSdk = 36`)
- JDK 11+
- Gradle (Kotlin DSL)

### Build Debug APK
```bash
gradle :app:assembleDebug
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`

### Run Protocol Unit Tests
```bash
gradle :app:testDebugUnitTest --tests com.example.BmsProtocolTest
```

---

## Troubleshooting

- **Battery not appearing during BLE scan:**
  - Make sure the battery is awake (some LiFePO4 BMS units enter Bluetooth sleep when idle with zero load/charge—apply a brief load or charger current to wake BLE).
  - Ensure no other app (such as the vendor app or Home Assistant ESPHome Bluetooth proxy) currently holds an exclusive BLE GATT connection to the battery—most BMS BLE chips only allow **one active GATT client at a time**.
  - Toggle **Show all BLE devices** on the **BLE Scan** tab if the battery broadcasts a non-standard name.
- **Connected, but no telemetry appears (or GATT status 147/133):**
  - SageBMS automatically avoids premature `requestMtu(517)` collisions, settles after scan stop & connect, and retries transient GATT link drops (`147`, `133`, `8`, `19`, `22`, `62`) up to 2 times.
  - If an error still occurs, **Protocol & BLE Diagnostics** automatically expands on the battery's detail screen—check the discovered GATT services and live `TX`/`RX` hex log, ensure Home Assistant / ESPHome Bluetooth proxy isn't holding the battery's single BLE slot, and test **Auto-Detect**, **JBD / Xiaoxiang**, **HumsiENK BMC (0xAA)**, **TDT / HumsiENK**, or **Daly Smart BMS**.
- **Android simultaneous BLE connection limits:**
  - Most modern Android devices reliably support 4–7 simultaneous BLE GATT links. If an older phone drops one battery when all 4 are connected, increase the **BLE Polling Interval** in Settings to `10s` or connect to batteries selectively.

---

## Acknowledgments

Protocol definitions, GATT UUIDs, command framing, and register mappings are informed by the open-source Home Assistant BLE BMS community:
- [patman15/BMS_BLE-HA](https://github.com/patman15/BMS_BLE-HA)
- [patman15/aiobmsble](https://github.com/patman15/aiobmsble)
