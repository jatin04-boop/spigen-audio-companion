package dev.spigenaudio.companion.ble

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.spigenaudio.companion.R
import dev.spigenaudio.companion.protocol.AncMode
import dev.spigenaudio.companion.protocol.AncScene
import dev.spigenaudio.companion.protocol.EqPreset
import dev.spigenaudio.companion.protocol.QcyA001Codec
import dev.spigenaudio.companion.protocol.QcyA001Constants
import dev.spigenaudio.companion.protocol.RcspAdvInfo
import dev.spigenaudio.companion.protocol.RcspCodec
import dev.spigenaudio.companion.protocol.RcspConstants
import dev.spigenaudio.companion.protocol.RcspFramer
import dev.spigenaudio.companion.protocol.RcspPacket
import dev.spigenaudio.companion.protocol.SpigenDeviceSpec
import dev.spigenaudio.companion.protocol.SpigenProtocolType
import dev.spigenaudio.companion.protocol.SupportedModels
import dev.spigenaudio.companion.storage.CompanionStore
import dev.spigenaudio.companion.storage.WidgetSnapshot
import dev.spigenaudio.companion.ui.MainActivity
import dev.spigenaudio.companion.widget.EqWidgetProvider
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

enum class BleLinkState {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    READY,
}

data class DiscoveredHeadset(
    val address: String,
    val name: String,
    val rssi: Int,
    val spec: SpigenDeviceSpec,
    val source: String,
    val batteryHint: Int? = null,
)

data class HeadphoneUiState(
    val linkState: BleLinkState = BleLinkState.DISCONNECTED,
    val activeSpec: SpigenDeviceSpec = SupportedModels.SPEC_SA_HP_P10,
    val connectedAddress: String? = null,
    val deviceName: String = "SA-HP P10",
    val firmwareVersion: String = "—",
    val leftBattery: Int? = null,
    val leftCharging: Boolean = false,
    val rightBattery: Int? = null,
    val rightCharging: Boolean = false,
    val boxBattery: Int? = null,
    val boxCharging: Boolean = false,
    val ancMode: AncMode = AncMode.NORMAL,
    val ancScene: AncScene = AncScene.ADAPTIVE,
    val ancLevel: Int = 2,
    val eqProtocolCmd: Int = RcspConstants.CUSTOM_CMD_EQ7,
    val selectedPresetId: String = "preset_default",
    val customGains: List<Double> = List(10) { 0.0 },
    val customPresets: List<EqPreset> = emptyList(),
    val hasUnsavedHeadsetEq: Boolean = false,
    val gamingMode: Boolean = false,
    val sleepMode: Boolean = false,
    val channelBalance: Int = 50,
    val autoReconnect: Boolean = true,
    val discovered: List<DiscoveredHeadset> = emptyList(),
    val statusMessage: String = "Ready to auto-connect",
    val lastConflictHint: String? = null,
    val logs: List<String> = emptyList(),
) {
    val allPresets: List<EqPreset> get() = activeSpec.builtInPresets + customPresets

    val effectiveBatteryPercent: Int?
        get() = if (activeSpec.isHeadwear) {
            leftBattery
        } else {
            listOfNotNull(leftBattery, rightBattery).minOrNull() ?: boxBattery
        }

    val batteryDisplayText: String
        get() = if (activeSpec.isHeadwear) {
            leftBattery?.let { "$it%${if (leftCharging) "+" else ""}" } ?: "--%"
        } else {
            val l = leftBattery?.let { "L:$it%" } ?: "L:--"
            val r = rightBattery?.let { "R:$it%" } ?: "R:--"
            val b = boxBattery?.let { " C:$it%" } ?: ""
            "$l $r$b"
        }

    val widgetBatteryText: String
        get() = effectiveBatteryPercent?.let { "$it%" } ?: "--%"

    val activeEqLabel: String
        get() = allPresets.firstOrNull { it.id == selectedPresetId }?.name
            ?: if (hasUnsavedHeadsetEq) "Headset Custom" else "Custom"
}

/**
 * Foreground BLE companion service managing serialized RCSP (A002) and QCY (A001) communication.
 * Supports official-app-style automatic model detection & one-tap auto-connect plus instant Home Screen Widget control.
 */
class HeadphoneBleService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var store: CompanionStore

    private val gattIoMutex = Mutex()
    private val connectMutex = Mutex()
    private val rcspFramer = RcspFramer()
    private val pendingRcsp = ConcurrentHashMap<Int, CompletableDeferred<RcspPacket>>()

    private var bluetoothManager: BluetoothManager? = null
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bleScanner: BluetoothLeScanner? = null
    private var activeScanCallback: ScanCallback? = null
    private val discoveredMap = linkedMapOf<String, DiscoveredHeadset>()

    private var gatt: BluetoothGatt? = null
    private var rcspWriteChar: BluetoothGattCharacteristic? = null
    private var rcspNotifyChar: BluetoothGattCharacteristic? = null

    private var a001SettingWriteChar: BluetoothGattCharacteristic? = null
    private var a001SettingNotifyChar: BluetoothGattCharacteristic? = null
    private var a001BatteryChar: BluetoothGattCharacteristic? = null
    private var a001VersionChar: BluetoothGattCharacteristic? = null
    private var a001EqChar: BluetoothGattCharacteristic? = null

    private var writeDeferred: CompletableDeferred<Boolean>? = null
    private var readDeferred: CompletableDeferred<ByteArray?>? = null
    private var descriptorDeferred: CompletableDeferred<Boolean>? = null
    private var mtuDeferred: CompletableDeferred<Int>? = null
    private var discoveryDeferred: CompletableDeferred<Int>? = null
    private var connectResultDeferred: CompletableDeferred<Boolean>? = null

    private var scanJob: Job? = null
    private var reconnectJob: Job? = null
    private var pollJob: Job? = null
    private var userInitiatedDisconnect = false
    private var reconnectAttempt = 0
    private var a001NoiseCmd: Int = 2
    private var autoConnectOnFind = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = CompanionStore(applicationContext)
        bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bluetoothAdapter = bluetoothManager?.adapter
        ensureNotificationChannel()
        restoreSavedDefaults()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_CONNECT -> {
                val addr = intent.getStringExtra(EXTRA_ADDRESS) ?: store.getLastDeviceAddress()
                val vendorId = intent.getIntExtra(EXTRA_VENDOR_ID, -1).takeIf { it > 0 } ?: store.getLastVendorId()
                val name = intent.getStringExtra(EXTRA_NAME) ?: store.getLastDeviceName() ?: "SA-HP P10"
                if (addr != null) {
                    ensureForeground("Connecting to $name...")
                    scope.launch { connectInternal(addr, name, vendorId) }
                } else {
                    ensureForeground("Searching for Spigen headset...")
                    scope.launch { startScanInternal(autoConnectSingle = true) }
                }
            }
            ACTION_AUTO_CONNECT -> {
                ensureForeground("Auto-detecting Spigen headset...")
                scope.launch { startAutoConnectFlow() }
            }
            ACTION_SCAN -> {
                val autoConnect = intent.getBooleanExtra(EXTRA_AUTO_CONNECT, false)
                ensureForeground("Scanning for Spigen devices...")
                scope.launch { startScanInternal(autoConnectSingle = autoConnect) }
            }
            ACTION_DISCONNECT -> {
                scope.launch {
                    disconnectInternal(userRequested = true)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            ACTION_SET_ANC -> {
                val modeName = intent.getStringExtra(EXTRA_ANC_MODE)
                val sceneName = intent.getStringExtra(EXTRA_ANC_SCENE)
                val cycleLevel = intent.getBooleanExtra(EXTRA_CYCLE_LEVEL, false)
                val mode = modeName?.let { runCatching { AncMode.valueOf(it) }.getOrNull() }
                val scene = sceneName?.let { runCatching { AncScene.valueOf(it) }.getOrNull() }
                if (mode != null) {
                    ensureForegroundIfPermitted()
                    scope.launch {
                        if (ensureConnectedForWidget()) {
                            val cur = _state.value
                            val nextLevel = if (cycleLevel && scene != null && scene.hasStrengthLevels) {
                                if (cur.ancMode == AncMode.ANC && cur.ancScene == scene) {
                                    (cur.ancLevel + 1) % 3
                                } else {
                                    scene.defaultLevel
                                }
                            } else {
                                null
                            }
                            setAncModeInternal(mode, scene, nextLevel)
                        }
                    }
                }
            }
            ACTION_APPLY_EQ -> {
                val presetId = intent.getStringExtra(EXTRA_PRESET_ID)
                if (presetId != null) {
                    ensureForegroundIfPermitted()
                    scope.launch {
                        if (ensureConnectedForWidget()) {
                            val preset = _state.value.allPresets.firstOrNull { it.id == presetId }
                            if (preset != null) applyPresetInternal(preset)
                        }
                    }
                }
            }
            ACTION_TOGGLE_GAMING -> {
                ensureForegroundIfPermitted()
                scope.launch {
                    if (ensureConnectedForWidget()) {
                        val next = !_state.value.gamingMode
                        setGamingModeInternal(next)
                        showToastOnMain(if (next) "Gaming mode ON" else "Gaming mode OFF")
                    }
                }
            }
            ACTION_IMPORT_EQ -> {
                ensureForegroundIfPermitted()
                scope.launch {
                    if (ensureConnectedForWidget()) {
                        val imported = importActiveEqInternal(autoNamePrefix = "Imported EQ")
                        val msg = if (imported != null) "Imported: ${imported.name}" else "Active EQ synced"
                        showToastOnMain(msg)
                    }
                }
            }
            ACTION_REFRESH -> {
                ensureForegroundIfPermitted()
                scope.launch {
                    if (ensureConnectedForWidget()) refreshAllStateInternal()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        instance = null
        scanJob?.cancel()
        reconnectJob?.cancel()
        pollJob?.cancel()
        closeGattSync()
        scope.cancel()
        super.onDestroy()
    }

    private fun restoreSavedDefaults() {
        val spec = store.getActiveSpec()
        val customPresets = store.getCustomPresets()
        val selectedId = store.getSelectedPresetId()
        val savedName = store.getLastDeviceName() ?: spec.title
        updateState(
            _state.value.copy(
                activeSpec = spec,
                deviceName = savedName,
                customPresets = customPresets,
                selectedPresetId = selectedId,
                autoReconnect = store.isAutoReconnectEnabled(),
            ),
        )
    }

    fun disconnect() {
        scope.launch {
            disconnectInternal(userRequested = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    fun setAutoReconnect(enabled: Boolean) {
        store.setAutoReconnectEnabled(enabled)
        updateState(_state.value.copy(autoReconnect = enabled))
    }

    fun setAncMode(mode: AncMode, scene: AncScene? = null, level: Int? = null) {
        scope.launch { setAncModeInternal(mode, scene, level) }
    }

    fun applyPreset(preset: EqPreset) {
        scope.launch { applyPresetInternal(preset) }
    }

    fun applyCustomGains(gains: List<Double>) {
        scope.launch { applyCustomGainsInternal(gains) }
    }

    fun saveCustomPreset(name: String): EqPreset? {
        val clean = name.trim()
        if (clean.isEmpty()) return null
        val cur = _state.value
        val spec = cur.activeSpec
        val newPreset = EqPreset(
            id = "custom_${System.currentTimeMillis()}",
            name = clean,
            freqs = spec.eqFreqs,
            gains = cur.customGains.take(10),
            qs = spec.eqDefaultQs,
            masterGain = RcspCodec.computeSafeMasterGain(spec.eqFreqs, cur.customGains, spec.eqDefaultQs),
            isBuiltIn = false,
            protocolIndex = 255,
        )
        val updated = cur.customPresets + newPreset
        store.saveCustomPresets(updated)
        store.saveSelectedPresetId(newPreset.id)
        updateState(
            cur.copy(
                customPresets = updated,
                selectedPresetId = newPreset.id,
                hasUnsavedHeadsetEq = false,
            ),
        )
        return newPreset
    }

    fun renameCustomPreset(id: String, newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty()) return
        val updated = _state.value.customPresets.map { if (it.id == id) it.copy(name = clean) else it }
        store.saveCustomPresets(updated)
        updateState(_state.value.copy(customPresets = updated))
    }

    fun deleteCustomPreset(id: String) {
        val cur = _state.value
        val updated = cur.customPresets.filterNot { it.id == id }
        val nextSelected = if (cur.selectedPresetId == id) "preset_default" else cur.selectedPresetId
        store.saveCustomPresets(updated)
        store.saveSelectedPresetId(nextSelected)
        updateState(cur.copy(customPresets = updated, selectedPresetId = nextSelected))
    }

    suspend fun importActiveEqFromHeadset(preferredName: String? = null): EqPreset? =
        importActiveEqInternal(autoNamePrefix = preferredName ?: "Imported EQ")

    fun importBackupJson(raw: String): Int {
        val incoming = runCatching { EqPreset.decodeList(raw) }.getOrDefault(emptyList())
        if (incoming.isEmpty()) return 0
        val existingIds = _state.value.customPresets.map { it.id }.toSet()
        val added = incoming.filter { it.id !in existingIds && !it.isBuiltIn }
        if (added.isEmpty()) return 0
        val updated = _state.value.customPresets + added
        store.saveCustomPresets(updated)
        updateState(_state.value.copy(customPresets = updated))
        return added.size
    }

    fun exportBackupJson(): String = EqPreset.encodeList(_state.value.customPresets)

    fun setGamingMode(enabled: Boolean) {
        scope.launch { setGamingModeInternal(enabled) }
    }

    private suspend fun setGamingModeInternal(enabled: Boolean) {
        val cur = _state.value
        updateState(cur.copy(gamingMode = enabled))
        if (cur.activeSpec.protocol == SpigenProtocolType.JIELI_RCSP_A002) {
            sendRcspCommand(
                RcspConstants.OP_ADV_SET_INFO,
                RcspCodec.buildSetAdvLtvParam(5, byteArrayOf(if (enabled) 2 else 1)),
            )
        } else {
            writeA001Setting(byteArrayOf(QcyA001Constants.CMD_GAMING_MODE.toByte(), 1, if (enabled) 1 else 0))
        }
    }

    fun setSleepMode(enabled: Boolean) {
        scope.launch {
            val cur = _state.value
            updateState(cur.copy(sleepMode = enabled))
            if (cur.activeSpec.protocol == SpigenProtocolType.JIELI_RCSP_A002) {
                sendRcspCommand(
                    RcspConstants.OP_ADV_SET_INFO,
                    RcspCodec.buildSetAdvLtvParam(10, byteArrayOf(if (enabled) 1 else 0)),
                )
            } else {
                writeA001Setting(byteArrayOf(QcyA001Constants.CMD_SLEEP_MODE.toByte(), 1, if (enabled) 1 else 0))
            }
        }
    }

    fun setChannelBalance(value: Int) {
        val clamped = value.coerceIn(0, 100)
        scope.launch {
            val cur = _state.value
            updateState(cur.copy(channelBalance = clamped))
            if (cur.activeSpec.protocol == SpigenProtocolType.JIELI_RCSP_A002) {
                sendRcspCommand(
                    RcspConstants.OP_ADV_SET_INFO,
                    RcspCodec.buildSetAdvLtvParam(12, byteArrayOf(clamped.toByte())),
                )
            } else {
                writeA001Setting(byteArrayOf(QcyA001Constants.CMD_BALANCE.toByte(), 1, clamped.toByte()))
            }
        }
    }

    /**
     * Official-app-style automatic headset detection:
     * 1) Try saved MAC if valid & nearby
     * 2) Otherwise scan active GATT / bonded BT / BLE CompanyID=21036 and auto-connect the first matching Spigen headset.
     */
    private suspend fun startAutoConnectFlow() {
        val savedAddr = store.getLastDeviceAddress()
        if (savedAddr != null) {
            val name = store.getLastDeviceName() ?: store.getActiveSpec().title
            val ok = connectInternal(savedAddr, name, store.getLastVendorId())
            if (ok) return
        }
        startScanInternal(autoConnectSingle = true)
    }

    private suspend fun ensureConnectedForWidget(): Boolean {
        if (_state.value.linkState == BleLinkState.READY && gatt != null) return true
        if (!hasConnectPermission()) {
            showToastOnMain("Open AudioCompanion to allow Bluetooth")
            openAppUi()
            return false
        }
        val lastAddr = store.getLastDeviceAddress()
        if (lastAddr != null) {
            val name = store.getLastDeviceName() ?: store.getActiveSpec().title
            return connectInternal(lastAddr, name, store.getLastVendorId())
        }
        showToastOnMain("Auto-detecting Spigen headset...")
        startScanInternal(autoConnectSingle = true)
        return _state.value.linkState == BleLinkState.READY
    }

    private fun openAppUi() {
        val i = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(i)
    }

    @SuppressLint("MissingPermission")
    private suspend fun startScanInternal(autoConnectSingle: Boolean) {
        if (!hasScanPermission() || !hasConnectPermission()) {
            updateState(_state.value.copy(statusMessage = "Bluetooth permission required"))
            return
        }
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            updateState(_state.value.copy(statusMessage = "Please turn ON Bluetooth"))
            return
        }

        stopScanInternal()
        autoConnectOnFind = autoConnectSingle
        discoveredMap.clear()
        updateState(
            _state.value.copy(
                linkState = if (_state.value.linkState == BleLinkState.READY) BleLinkState.READY else BleLinkState.SCANNING,
                discovered = emptyList(),
                statusMessage = if (autoConnectSingle) "Auto-detecting your Spigen headset..." else "Scanning for Spigen headsets...",
                lastConflictHint = null,
            ),
        )

        // 1) Active system GATT devices matching supported Spigen models
        runCatching {
            bluetoothManager?.getConnectedDevices(BluetoothProfile.GATT).orEmpty().forEach { dev ->
                val spec = SupportedModels.matchSupportedSpec(deviceName = dev.name)
                if (spec != null) {
                    discoveredMap[dev.address] = DiscoveredHeadset(
                        address = dev.address,
                        name = dev.name ?: spec.title,
                        rssi = -45,
                        spec = spec,
                        source = "Active GATT",
                    )
                }
            }
        }

        // 2) Paired system Bluetooth devices matching supported Spigen models
        runCatching {
            adapter.bondedDevices.orEmpty().forEach { dev ->
                val spec = SupportedModels.matchSupportedSpec(deviceName = dev.name)
                if (spec != null && !discoveredMap.containsKey(dev.address)) {
                    discoveredMap[dev.address] = DiscoveredHeadset(
                        address = dev.address,
                        name = dev.name ?: spec.title,
                        rssi = -60,
                        spec = spec,
                        source = "Paired",
                    )
                }
            }
        }
        publishDiscovered()

        // If auto-connecting and exactly 1 Active GATT Spigen device is already up, connect right away
        if (autoConnectOnFind && discoveredMap.size == 1 && discoveredMap.values.first().source == "Active GATT") {
            val hit = discoveredMap.values.first()
            autoConnectOnFind = false
            stopScanInternal()
            connectInternal(hit.address, hit.name, hit.spec.vendorId)
            return
        }

        // 3) Live BLE scan strictly matching Spigen CompanyID (21036) or supported Spigen model names
        val scanner = adapter.bluetoothLeScanner ?: return
        bleScanner = scanner
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val record = result.scanRecord
                val spigenMfg = record?.getManufacturerSpecificData(SupportedModels.SPIGEN_COMPANY_ID)
                val qcyMfg = record?.getManufacturerSpecificData(SupportedModels.QCY_COMPANY_ID)
                val rawMfg = spigenMfg ?: qcyMfg

                var vendorId: Int? = null
                var batteryHint: Int? = null
                if (rawMfg != null && rawMfg.size >= 8) {
                    vendorId = (rawMfg[1].toInt() and 0xFF) + ((rawMfg[0].toInt() shl 8) and 0xFF00)
                    val b = rawMfg[5].toInt() and 0x7F
                    if (b in 1..100) batteryHint = b
                }

                val advName = record?.deviceName ?: dev.name
                val companyMatched = if (spigenMfg != null) SupportedModels.SPIGEN_COMPANY_ID else null
                val spec = SupportedModels.matchSupportedSpec(
                    vendorId = vendorId,
                    deviceName = advName,
                    companyId = companyMatched,
                ) ?: return

                val displayName = advName?.takeIf { it.isNotBlank() } ?: spec.title
                val source = when {
                    spigenMfg != null -> "Spigen BLE"
                    qcyMfg != null -> "QCY/Spigen BLE"
                    else -> "BLE Scan"
                }
                val entry = DiscoveredHeadset(
                    address = dev.address,
                    name = displayName,
                    rssi = result.rssi,
                    spec = spec,
                    source = source,
                    batteryHint = batteryHint,
                )
                discoveredMap[dev.address] = entry
                publishDiscovered()

                // Auto-detect & connect immediately on first genuine Spigen BLE advertisement
                if (autoConnectOnFind && spigenMfg != null) {
                    autoConnectOnFind = false
                    scope.launch {
                        stopScanInternal()
                        connectInternal(entry.address, entry.name, entry.spec.vendorId)
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                addLog("BLE scan failed: code=$errorCode")
            }
        }
        activeScanCallback = callback

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        runCatching { scanner.startScan(null, settings, callback) }
            .onFailure { addLog("startScan error: ${it.message}") }

        scanJob = scope.launch {
            delay(8_000)
            stopScanInternal()
            val cur = _state.value
            if (autoConnectOnFind && discoveredMap.size == 1) {
                autoConnectOnFind = false
                val only = discoveredMap.values.first()
                connectInternal(only.address, only.name, only.spec.vendorId)
                return@launch
            }
            if (cur.linkState == BleLinkState.SCANNING) {
                updateState(
                    cur.copy(
                        linkState = BleLinkState.DISCONNECTED,
                        statusMessage = if (discoveredMap.isEmpty()) {
                            "No supported Spigen headset found. Power ON headphones & retry."
                        } else {
                            "Found ${discoveredMap.size} Spigen headset(s) — tap one to connect"
                        },
                    ),
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        scanJob?.cancel()
        scanJob = null
        val cb = activeScanCallback
        activeScanCallback = null
        if (cb != null && hasScanPermission()) {
            runCatching { bleScanner?.stopScan(cb) }
        }
    }

    private fun publishDiscovered() {
        updateState(_state.value.copy(discovered = discoveredMap.values.toList()))
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectInternal(address: String, name: String, vendorId: Int?): Boolean =
        connectMutex.withLock {
            if (_state.value.linkState == BleLinkState.READY &&
                gatt != null &&
                _state.value.connectedAddress.equals(address, ignoreCase = true)
            ) {
                return@withLock true
            }
            connectInternalLocked(address, name, vendorId)
        }

    @SuppressLint("MissingPermission")
    private suspend fun connectInternalLocked(address: String, name: String, vendorId: Int?): Boolean {
        if (!hasConnectPermission()) {
            updateState(_state.value.copy(statusMessage = "Bluetooth permission required"))
            return false
        }
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            updateState(_state.value.copy(statusMessage = "Bluetooth is OFF"))
            return false
        }

        stopScanInternal()
        reconnectJob?.cancel()
        userInitiatedDisconnect = false

        updateState(
            _state.value.copy(
                linkState = BleLinkState.CONNECTING,
                deviceName = name,
                statusMessage = "Connecting to $name...",
                lastConflictHint = null,
            ),
        )
        addLog("Connecting GATT -> $address ($name)")

        closeGattSync()
        rcspFramer.reset()
        failPendingCommands()

        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull()
        if (device == null) {
            updateState(_state.value.copy(linkState = BleLinkState.DISCONNECTED, statusMessage = "Invalid MAC address"))
            return false
        }

        val connDeferred = CompletableDeferred<Boolean>()
        val discDeferred = CompletableDeferred<Int>()
        connectResultDeferred = connDeferred
        discoveryDeferred = discDeferred

        val newGatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        if (newGatt == null) {
            updateState(_state.value.copy(linkState = BleLinkState.DISCONNECTED, statusMessage = "connectGatt returned null"))
            return false
        }
        gatt = newGatt

        val connected = withTimeoutOrNull(12_000) { connDeferred.await() } ?: false
        if (!connected) {
            addLog("BLE connect timeout/failed")
            closeGattSync()
            updateState(
                _state.value.copy(
                    linkState = BleLinkState.DISCONNECTED,
                    statusMessage = "Connection timed out. Turn headphones ON and tap Retry.",
                ),
            )
            return false
        }

        val discStatus = withTimeoutOrNull(8_000) { discDeferred.await() } ?: -1
        if (discStatus != BluetoothGatt.GATT_SUCCESS) {
            addLog("Service discovery failed: status=$discStatus")
            closeGattSync()
            updateState(
                _state.value.copy(
                    linkState = BleLinkState.DISCONNECTED,
                    statusMessage = "Service discovery failed",
                ),
            )
            return false
        }

        val svcA002 = newGatt.getService(RcspConstants.SERVICE_UUID)
        val svcA001 = newGatt.getService(QcyA001Constants.SERVICE_UUID)
        val resolvedProtocol = when {
            svcA002 != null -> SpigenProtocolType.JIELI_RCSP_A002
            svcA001 != null -> SpigenProtocolType.QCY_WUQI_A001
            else -> null
        }

        if (resolvedProtocol == null) {
            val conflictMsg = "Spigen audio service busy/not found. Close official Spigen Audio app from recent apps and retry."
            addLog(conflictMsg)
            closeGattSync()
            updateState(
                _state.value.copy(
                    linkState = BleLinkState.DISCONNECTED,
                    statusMessage = "Close official Spigen app & retry",
                    lastConflictHint = conflictMsg,
                ),
            )
            return false
        }

        val verifiedSpec = SupportedModels.inferFallbackAfterGattVerify(
            vendorId = vendorId,
            deviceName = name,
            protocol = resolvedProtocol,
        )
        if (verifiedSpec == null) {
            val blockedMsg = "Blocked: $name is not a supported Spigen Audio headset."
            addLog(blockedMsg)
            closeGattSync()
            updateState(
                _state.value.copy(
                    linkState = BleLinkState.DISCONNECTED,
                    statusMessage = blockedMsg,
                ),
            )
            return false
        }

        requestMtuSync(512)

        val setupOk = if (svcA002 != null) setupA002(svcA002) else setupA001(svcA001!!)
        if (!setupOk) {
            closeGattSync()
            updateState(
                _state.value.copy(
                    linkState = BleLinkState.DISCONNECTED,
                    statusMessage = "Failed to initialize BLE notifications",
                ),
            )
            return false
        }

        store.saveLastDevice(address, name, verifiedSpec.vendorId)
        reconnectAttempt = 0
        updateState(
            _state.value.copy(
                linkState = BleLinkState.READY,
                activeSpec = verifiedSpec,
                connectedAddress = address,
                deviceName = name,
                statusMessage = "Connected • ${verifiedSpec.title}",
                lastConflictHint = null,
            ),
        )
        ensureForeground("${verifiedSpec.title} connected")
        addLog("Ready on ${verifiedSpec.title} (${verifiedSpec.protocol})")

        refreshAllStateInternal()
        startPolling()
        return true
    }

    private suspend fun setupA002(service: android.bluetooth.BluetoothGattService): Boolean {
        val w = service.getCharacteristic(RcspConstants.WRITE_CHAR_UUID)
        val n = service.getCharacteristic(RcspConstants.NOTIFY_CHAR_UUID)
        if (w == null || n == null) return false
        rcspWriteChar = w
        rcspNotifyChar = n
        return enableNotifySync(n)
    }

    private suspend fun setupA001(service: android.bluetooth.BluetoothGattService): Boolean {
        a001SettingWriteChar = service.getCharacteristic(QcyA001Constants.CHAR_SETTING_WRITE)
        a001SettingNotifyChar = service.getCharacteristic(QcyA001Constants.CHAR_SETTING_NOTIFY)
        a001BatteryChar = service.getCharacteristic(QcyA001Constants.CHAR_BATTERY)
        a001VersionChar = service.getCharacteristic(QcyA001Constants.CHAR_VERSION)
        a001EqChar = service.getCharacteristic(QcyA001Constants.CHAR_EQ)

        if (a001SettingWriteChar == null && a001BatteryChar == null) return false
        a001SettingNotifyChar?.let { enableNotifySync(it) }
        a001BatteryChar?.let { ch ->
            if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) enableNotifySync(ch)
        }
        return true
    }

    private suspend fun disconnectInternal(userRequested: Boolean) {
        userInitiatedDisconnect = userRequested
        reconnectJob?.cancel()
        pollJob?.cancel()
        closeGattSync()
        failPendingCommands()
        updateState(
            _state.value.copy(
                linkState = BleLinkState.DISCONNECTED,
                connectedAddress = null,
                statusMessage = if (userRequested) "Disconnected" else "Connection lost",
            ),
        )
    }

    @SuppressLint("MissingPermission")
    private fun closeGattSync() {
        val existing = gatt
        gatt = null
        rcspWriteChar = null
        rcspNotifyChar = null
        a001SettingWriteChar = null
        a001SettingNotifyChar = null
        a001BatteryChar = null
        a001VersionChar = null
        a001EqChar = null

        if (existing != null && hasConnectPermission()) {
            runCatching { existing.disconnect() }
            runCatching { existing.close() }
        }
    }

    private fun failPendingCommands() {
        pendingRcsp.values.forEach { d -> if (!d.isCompleted) d.cancel() }
        pendingRcsp.clear()
        writeDeferred?.complete(false)
        readDeferred?.complete(null)
        descriptorDeferred?.complete(false)
        mtuDeferred?.complete(23)
        discoveryDeferred?.complete(-1)
        connectResultDeferred?.complete(false)
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (true) {
                delay(45_000)
                if (_state.value.linkState != BleLinkState.READY) break
                if (_state.value.activeSpec.protocol == SpigenProtocolType.JIELI_RCSP_A002) {
                    sendRcspCommand(RcspConstants.OP_ADV_GET_INFO, RcspCodec.buildGetAdvInfoParam())
                } else {
                    readA001Battery()
                }
            }
        }
    }

    private suspend fun refreshAllStateInternal() {
        val spec = _state.value.activeSpec
        if (spec.protocol == SpigenProtocolType.JIELI_RCSP_A002) {
            sendRcspCommand(RcspConstants.OP_GET_TARGET_INFO, RcspCodec.buildGetTargetInfoParam())
            sendRcspCommand(RcspConstants.OP_ADV_GET_INFO, RcspCodec.buildGetAdvInfoParam())
            if (spec.supportsMultiModeAncScenes) {
                readCustomCmd(RcspConstants.CUSTOM_CMD_ANC_SCENE)
            }
            readCustomCmd(RcspConstants.CUSTOM_CMD_EQ6)
            readCustomCmd(RcspConstants.CUSTOM_CMD_EQ7)
        } else {
            readA001Battery()
            a001VersionChar?.let { ch ->
                readCharSync(ch)?.let { raw ->
                    updateState(_state.value.copy(firmwareVersion = QcyA001Codec.parseVersion(raw)))
                }
            }
            a001EqChar?.let { ch ->
                readCharSync(ch)?.let { raw ->
                    QcyA001Codec.parseEqRead(raw)?.let { eq -> applyReadEqToState(eq.eqType, eq.gains) }
                }
            }
            writeA001Setting(byteArrayOf(QcyA001Constants.CMD_REQUEST_DATA.toByte(), 1, QcyA001Constants.CMD_NOISE_MODE.toByte()))
            writeA001Setting(byteArrayOf(QcyA001Constants.CMD_REQUEST_DATA.toByte(), 1, QcyA001Constants.CMD_BALANCE.toByte()))
        }
    }

    private suspend fun readA001Battery() {
        val ch = a001BatteryChar ?: return
        val raw = readCharSync(ch) ?: return
        onA001BatteryBytes(raw)
    }

    private suspend fun setAncModeInternal(mode: AncMode, scene: AncScene? = null, level: Int? = null) {
        val cur = _state.value
        val nextScene = scene ?: cur.ancScene
        val nextLevel = level ?: cur.ancLevel
        updateState(cur.copy(ancMode = mode, ancScene = nextScene, ancLevel = nextLevel))

        val spec = cur.activeSpec
        if (spec.protocol == SpigenProtocolType.JIELI_RCSP_A002) {
            if (spec.supportsMultiModeAncScenes) {
                val (m, s, l) = when (mode) {
                    AncMode.ANC -> Triple(1, nextScene.sceneId, nextLevel)
                    AncMode.TRANSPARENCY -> Triple(3, 2, 4)
                    AncMode.NORMAL -> Triple(2, 0, 0)
                }
                sendRcspCommand(RcspConstants.OP_CUSTOM, RcspCodec.buildAncSceneCustomParam(m, s, l))
            } else {
                val m = when (mode) {
                    AncMode.ANC -> 1
                    AncMode.TRANSPARENCY -> 3
                    AncMode.NORMAL -> 2
                }
                sendRcspCommand(
                    RcspConstants.OP_ADV_SET_INFO,
                    RcspCodec.buildSetAdvLtvParam(11, byteArrayOf(m.toByte(), 0, 0, 0, 0, 0, 0, 0)),
                )
            }
        } else {
            val cmdVal = when (mode) {
                AncMode.NORMAL -> 2
                AncMode.TRANSPARENCY -> 164
                AncMode.ANC -> {
                    if (nextScene == AncScene.ANTI_WIND) 113
                    else {
                        val base = nextScene.a001BaseCmd.takeIf { it > 0 } ?: 97
                        base + nextLevel.coerceIn(0, 2)
                    }
                }
            }
            a001NoiseCmd = cmdVal
            writeA001Setting(byteArrayOf(QcyA001Constants.CMD_NOISE_MODE.toByte(), 1, cmdVal.toByte()))
        }
    }

    private suspend fun applyPresetInternal(preset: EqPreset) {
        val cur = _state.value
        val nextGains = if (preset.gains.size >= 10) preset.gains.take(10) else cur.customGains
        store.saveSelectedPresetId(preset.id)
        updateState(
            cur.copy(
                selectedPresetId = preset.id,
                hasUnsavedHeadsetEq = false,
                customGains = nextGains,
            ),
        )

        if (cur.activeSpec.protocol == SpigenProtocolType.JIELI_RCSP_A002) {
            val safeMaster = if (preset.isBuiltIn) {
                preset.masterGain
            } else {
                RcspCodec.computeSafeMasterGain(preset.freqs, preset.gains, preset.qs)
            }
            sendRcspCommand(
                RcspConstants.OP_CUSTOM,
                RcspCodec.buildEqParametricPayload(
                    cmdId = cur.eqProtocolCmd,
                    eqIndex = preset.protocolIndex,
                    masterGain = safeMaster,
                    freqs = preset.freqs,
                    gains = preset.gains,
                    qs = preset.qs,
                ),
            )
        } else {
            val ch = a001EqChar ?: return
            writeCharSync(ch, QcyA001Codec.buildEqWrite(preset.protocolIndex, preset.gains))
        }
    }

    private suspend fun applyCustomGainsInternal(gains: List<Double>) {
        val clamped = gains.take(10).map { it.coerceIn(-8.0, 8.0) }
        val cur = _state.value
        updateState(
            cur.copy(
                customGains = clamped,
                selectedPresetId = "custom_live",
                hasUnsavedHeadsetEq = false,
            ),
        )
        val spec = cur.activeSpec
        if (spec.protocol == SpigenProtocolType.JIELI_RCSP_A002) {
            val safeMaster = RcspCodec.computeSafeMasterGain(spec.eqFreqs, clamped, spec.eqDefaultQs)
            sendRcspCommand(
                RcspConstants.OP_CUSTOM,
                RcspCodec.buildEqParametricPayload(
                    cmdId = cur.eqProtocolCmd,
                    eqIndex = 255,
                    masterGain = safeMaster,
                    freqs = spec.eqFreqs,
                    gains = clamped,
                    qs = spec.eqDefaultQs,
                ),
            )
        } else {
            val ch = a001EqChar ?: return
            writeCharSync(ch, QcyA001Codec.buildEqWrite(255, clamped))
        }
    }

    private suspend fun importActiveEqInternal(autoNamePrefix: String): EqPreset? {
        val cur = _state.value
        if (cur.activeSpec.protocol == SpigenProtocolType.JIELI_RCSP_A002) {
            readCustomCmd(RcspConstants.CUSTOM_CMD_EQ6)
            readCustomCmd(RcspConstants.CUSTOM_CMD_EQ7)
        } else {
            a001EqChar?.let { ch ->
                readCharSync(ch)?.let { raw ->
                    QcyA001Codec.parseEqRead(raw)?.let { eq -> applyReadEqToState(eq.eqType, eq.gains) }
                }
            }
        }

        val refreshed = _state.value
        if (!refreshed.hasUnsavedHeadsetEq) {
            return refreshed.allPresets.firstOrNull { it.id == refreshed.selectedPresetId }
        }

        val nextIdx = refreshed.customPresets.size + 1
        val finalName = if (autoNamePrefix == "Imported EQ") "My EQ $nextIdx" else autoNamePrefix
        val saved = saveCustomPreset(finalName)
        if (saved != null) {
            store.pinEqToWidget(saved.id)
            EqWidgetProvider.notifyWidgetDataChanged(applicationContext)
        }
        addLog("Imported active headset EQ -> $finalName")
        return saved
    }

    private suspend fun readCustomCmd(cmdId: Int) {
        sendRcspCommand(RcspConstants.OP_CUSTOM, RcspCodec.buildReadCustomParam(cmdId))
    }

    private suspend fun sendRcspCommand(opCode: Int, paramData: ByteArray = ByteArray(0)): RcspPacket? {
        val ch = rcspWriteChar ?: return null
        val sn = RcspCodec.nextSn()
        val deferred = CompletableDeferred<RcspPacket>()
        pendingRcsp[sn] = deferred

        val frame = RcspCodec.packCommand(opCode, sn, paramData, hasResponse = true)
        addLog("TX(A002): ${RcspCodec.toHex(frame)}")
        if (!writeCharSync(ch, frame)) {
            pendingRcsp.remove(sn)
            return null
        }
        val resp = withTimeoutOrNull(3_000) { deferred.await() }
        if (resp == null) {
            pendingRcsp.remove(sn)
            addLog("RCSP timeout op=$opCode sn=$sn")
        }
        return resp
    }

    private suspend fun writeA001Setting(payload: ByteArray) {
        val ch = a001SettingWriteChar ?: return
        val frame = QcyA001Codec.wrapSettingFrame(payload)
        addLog("TX(A001): ${RcspCodec.toHex(frame)}")
        writeCharSync(ch, frame)
    }

    @SuppressLint("MissingPermission")
    private suspend fun enableNotifySync(char: BluetoothGattCharacteristic): Boolean = gattIoMutex.withLock {
        val g = gatt ?: return false
        if (!hasConnectPermission()) return false
        g.setCharacteristicNotification(char, true)
        val cccd = char.getDescriptor(RcspConstants.CCCD_UUID) ?: return true
        val def = CompletableDeferred<Boolean>()
        descriptorDeferred = def
        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
        if (!started) {
            descriptorDeferred = null
            return false
        }
        val ok = withTimeoutOrNull(2_000) { def.await() } ?: false
        descriptorDeferred = null
        delay(80)
        ok
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestMtuSync(mtu: Int): Int = gattIoMutex.withLock {
        val g = gatt ?: return 23
        if (!hasConnectPermission()) return 23
        val def = CompletableDeferred<Int>()
        mtuDeferred = def
        val started = runCatching { g.requestMtu(mtu) }.getOrDefault(false)
        if (!started) {
            mtuDeferred = null
            return 23
        }
        val res = withTimeoutOrNull(1_800) { def.await() } ?: 23
        mtuDeferred = null
        delay(60)
        res
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeCharSync(char: BluetoothGattCharacteristic, data: ByteArray): Boolean =
        gattIoMutex.withLock {
            val g = gatt ?: return false
            if (!hasConnectPermission()) return false
            val writeType = if ((char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 &&
                (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) == 0
            ) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }

            if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) {
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(char, data, writeType) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    char.value = data
                    @Suppress("DEPRECATION")
                    char.writeType = writeType
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(char)
                }
                delay(25)
                return ok
            }

            val def = CompletableDeferred<Boolean>()
            writeDeferred = def
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(char, data, writeType) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                char.value = data
                @Suppress("DEPRECATION")
                char.writeType = writeType
                @Suppress("DEPRECATION")
                g.writeCharacteristic(char)
            }
            if (!started) {
                writeDeferred = null
                return false
            }
            val ok = withTimeoutOrNull(2_500) { def.await() } ?: false
            writeDeferred = null
            ok
        }

    @SuppressLint("MissingPermission")
    private suspend fun readCharSync(char: BluetoothGattCharacteristic): ByteArray? = gattIoMutex.withLock {
        val g = gatt ?: return null
        if (!hasConnectPermission()) return null
        val def = CompletableDeferred<ByteArray?>()
        readDeferred = def
        if (!g.readCharacteristic(char)) {
            readDeferred = null
            return null
        }
        val bytes = withTimeoutOrNull(2_500) { def.await() }
        readDeferred = null
        bytes
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connectResultDeferred?.complete(true)
                if (hasConnectPermission()) {
                    if (!g.discoverServices()) discoveryDeferred?.complete(-1)
                } else {
                    discoveryDeferred?.complete(-1)
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectResultDeferred?.complete(false)
                discoveryDeferred?.complete(-1)
                if (_state.value.linkState == BleLinkState.READY) {
                    addLog("Disconnected unexpectedly (status=$status)")
                    scope.launch { handleUnexpectedDisconnect() }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            discoveryDeferred?.complete(status)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            addLog("MTU=$mtu")
            mtuDeferred?.complete(mtu)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            descriptorDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writeDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            readDeferred?.complete(if (status == BluetoothGatt.GATT_SUCCESS) value else null)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            readDeferred?.complete(if (status == BluetoothGatt.GATT_SUCCESS) characteristic.value else null)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handleIncomingNotify(characteristic.uuid, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            handleIncomingNotify(characteristic.uuid, value)
        }
    }

    private fun handleIncomingNotify(charUuid: java.util.UUID, value: ByteArray) {
        when (charUuid) {
            RcspConstants.NOTIFY_CHAR_UUID -> onRcspNotifyBytes(value)
            QcyA001Constants.CHAR_BATTERY -> onA001BatteryBytes(value)
            QcyA001Constants.CHAR_SETTING_NOTIFY -> onA001SettingNotify(value)
        }
    }

    private fun onRcspNotifyBytes(chunk: ByteArray) {
        addLog("RX(A002): ${RcspCodec.toHex(chunk)}")
        for (pkt in rcspFramer.feed(chunk)) {
            if (!pkt.isCommand) {
                pendingRcsp.remove(pkt.opCodeSn)?.complete(pkt)
                handleRcspResponse(pkt)
            } else {
                handleRcspDeviceCommand(pkt)
            }
        }
    }

    private fun handleRcspDeviceCommand(pkt: RcspPacket) {
        if (pkt.opCode == RcspConstants.OP_ADV_DEV_REQUEST_OP) {
            if (pkt.hasResponse) {
                scope.launch {
                    rcspWriteChar?.let { ch -> writeCharSync(ch, RcspCodec.packResponse(pkt.opCode, pkt.opCodeSn)) }
                    sendRcspCommand(RcspConstants.OP_ADV_GET_INFO, RcspCodec.buildGetAdvInfoParam())
                }
            }
            return
        }
        if (pkt.opCode == RcspConstants.OP_ADV_DEVICE_NOTIFY) {
            if (pkt.hasResponse) {
                scope.launch {
                    rcspWriteChar?.let { ch -> writeCharSync(ch, RcspCodec.packResponse(pkt.opCode, pkt.opCodeSn)) }
                }
            }
            return
        }
        if (pkt.opCode == RcspConstants.OP_CUSTOM) {
            if (pkt.hasResponse) {
                scope.launch {
                    rcspWriteChar?.let { ch -> writeCharSync(ch, RcspCodec.packResponse(pkt.opCode, pkt.opCodeSn)) }
                }
            }
            parseRcspCustomPayload(pkt.data)
        }
    }

    private fun handleRcspResponse(pkt: RcspPacket) {
        if (pkt.status != 0) {
            addLog("RCSP op=${pkt.opCode} status=${pkt.status}")
            return
        }
        when (pkt.opCode) {
            RcspConstants.OP_GET_TARGET_INFO -> {
                val info = RcspCodec.parseTargetInfo(pkt.data)
                val cur = _state.value
                updateState(
                    cur.copy(
                        firmwareVersion = info.firmwareVersion ?: cur.firmwareVersion,
                        leftBattery = info.battery?.takeIf { it in 1..100 } ?: cur.leftBattery,
                        deviceName = info.name?.takeIf { it.isNotBlank() } ?: cur.deviceName,
                    ),
                )
            }
            RcspConstants.OP_ADV_GET_INFO -> applyAdvInfo(RcspCodec.parseAdvInfo(pkt.data))
            RcspConstants.OP_CUSTOM -> parseRcspCustomPayload(pkt.data)
        }
    }

    private fun applyAdvInfo(info: RcspAdvInfo) {
        val cur = _state.value
        val nextAncMode = when (info.noiseMode) {
            1 -> AncMode.ANC
            3 -> AncMode.TRANSPARENCY
            2 -> AncMode.NORMAL
            else -> cur.ancMode
        }
        updateState(
            cur.copy(
                leftBattery = info.leftBattery?.takeIf { it in 1..100 } ?: cur.leftBattery,
                leftCharging = if (info.leftBattery != null) info.leftCharging else cur.leftCharging,
                rightBattery = info.rightBattery?.takeIf { it in 1..100 } ?: cur.rightBattery,
                rightCharging = if (info.rightBattery != null) info.rightCharging else cur.rightCharging,
                boxBattery = info.boxBattery?.takeIf { it in 1..100 } ?: cur.boxBattery,
                boxCharging = if (info.boxBattery != null) info.boxCharging else cur.boxCharging,
                deviceName = info.deviceName?.takeIf { it.isNotBlank() } ?: cur.deviceName,
                gamingMode = info.gamingMode ?: cur.gamingMode,
                sleepMode = info.sleepMode ?: cur.sleepMode,
                channelBalance = info.volumeBalance?.coerceIn(0, 100) ?: cur.channelBalance,
                ancMode = nextAncMode,
            ),
        )
    }

    private fun parseRcspCustomPayload(data: ByteArray) {
        if (data.size < 2) return
        val cmdId = data[0].toInt() and 0xFF
        val len = data[1].toInt() and 0xFF
        if (data.size < len + 2) return
        val body = data.copyOfRange(2, 2 + len)

        when (cmdId) {
            RcspConstants.CUSTOM_CMD_ANC_SCENE -> {
                if (body.size >= 3) {
                    val mode = body[0].toInt() and 0xFF
                    val sceneId = body[1].toInt() and 0xFF
                    val level = body[2].toInt() and 0xFF
                    val cur = _state.value
                    when (mode) {
                        3 -> updateState(cur.copy(ancMode = AncMode.TRANSPARENCY))
                        2 -> updateState(cur.copy(ancMode = AncMode.NORMAL))
                        else -> updateState(
                            cur.copy(
                                ancMode = AncMode.ANC,
                                ancScene = AncScene.fromSceneId(sceneId),
                                ancLevel = level,
                            ),
                        )
                    }
                }
            }
            RcspConstants.CUSTOM_CMD_EQ6, RcspConstants.CUSTOM_CMD_EQ7 -> {
                val eq = RcspCodec.parseEqCustomPayload(cmdId, body) ?: return
                updateState(_state.value.copy(eqProtocolCmd = cmdId))
                applyReadEqToState(eq.index, eq.gains)
            }
        }
    }

    private fun onA001BatteryBytes(raw: ByteArray) {
        val b = QcyA001Codec.parseBattery(raw) ?: return
        val cur = _state.value
        updateState(
            cur.copy(
                leftBattery = b.left.takeIf { it in 1..100 } ?: cur.leftBattery,
                leftCharging = b.leftCharging,
                rightBattery = b.right.takeIf { it in 1..100 } ?: cur.rightBattery,
                rightCharging = b.rightCharging,
                boxBattery = b.box.takeIf { it in 1..100 } ?: cur.boxBattery,
                boxCharging = b.boxCharging,
            ),
        )
    }

    private fun onA001SettingNotify(raw: ByteArray) {
        addLog("RX(A001): ${RcspCodec.toHex(raw)}")
        for (frame in QcyA001Codec.parseSettingFrames(raw)) {
            val cur = _state.value
            when (frame.cmdId) {
                QcyA001Constants.CMD_GAMING_MODE ->
                    if (frame.data.isNotEmpty()) updateState(cur.copy(gamingMode = frame.data[0].toInt() == 1))
                QcyA001Constants.CMD_SLEEP_MODE ->
                    if (frame.data.isNotEmpty()) updateState(cur.copy(sleepMode = frame.data[0].toInt() == 1))
                QcyA001Constants.CMD_BALANCE ->
                    if (frame.data.isNotEmpty()) updateState(cur.copy(channelBalance = (frame.data[0].toInt() and 0xFF).coerceIn(0, 100)))
                QcyA001Constants.CMD_NOISE_MODE -> if (frame.data.isNotEmpty()) {
                    a001NoiseCmd = frame.data[0].toInt() and 0xFF
                    when {
                        a001NoiseCmd in 160..166 -> updateState(cur.copy(ancMode = AncMode.TRANSPARENCY))
                        a001NoiseCmd == 2 || a001NoiseCmd == 0 -> updateState(cur.copy(ancMode = AncMode.NORMAL))
                        a001NoiseCmd in 65..67 -> updateState(cur.copy(ancMode = AncMode.ANC, ancScene = AncScene.INDOOR, ancLevel = a001NoiseCmd - 65))
                        a001NoiseCmd in 81..83 -> updateState(cur.copy(ancMode = AncMode.ANC, ancScene = AncScene.COMMUTING, ancLevel = a001NoiseCmd - 81))
                        a001NoiseCmd in 97..99 -> updateState(cur.copy(ancMode = AncMode.ANC, ancScene = AncScene.NOISY, ancLevel = a001NoiseCmd - 97))
                        a001NoiseCmd == 113 -> updateState(cur.copy(ancMode = AncMode.ANC, ancScene = AncScene.ANTI_WIND, ancLevel = 0))
                        else -> updateState(cur.copy(ancMode = AncMode.ANC))
                    }
                }
                RcspConstants.CUSTOM_CMD_EQ6, RcspConstants.CUSTOM_CMD_EQ7 -> {
                    val eq = RcspCodec.parseEqCustomPayload(frame.cmdId, frame.data) ?: continue
                    updateState(cur.copy(eqProtocolCmd = frame.cmdId))
                    applyReadEqToState(eq.index, eq.gains)
                }
            }
        }
    }

    private fun applyReadEqToState(eqIndex: Int, gains: List<Double>) {
        val cur = _state.value
        val nextGains = if (gains.size >= 10) gains.take(10).map { it.coerceIn(-8.0, 8.0) } else cur.customGains
        val builtInMatch = cur.activeSpec.builtInPresets.firstOrNull { it.protocolIndex == eqIndex }

        if (builtInMatch != null) {
            store.saveSelectedPresetId(builtInMatch.id)
            updateState(cur.copy(customGains = nextGains, selectedPresetId = builtInMatch.id, hasUnsavedHeadsetEq = false))
            return
        }

        val savedMatch = cur.customPresets.firstOrNull { preset ->
            preset.gains.size >= nextGains.size &&
                nextGains.indices.all { i -> kotlin.math.abs(preset.gains[i] - nextGains[i]) <= 0.25 }
        }
        if (savedMatch != null) {
            store.saveSelectedPresetId(savedMatch.id)
            updateState(cur.copy(customGains = nextGains, selectedPresetId = savedMatch.id, hasUnsavedHeadsetEq = false))
        } else {
            val nonZero = nextGains.any { kotlin.math.abs(it) > 0.1 }
            updateState(cur.copy(customGains = nextGains, selectedPresetId = "custom_live", hasUnsavedHeadsetEq = nonZero))
        }
    }

    private suspend fun handleUnexpectedDisconnect() {
        closeGattSync()
        failPendingCommands()
        pollJob?.cancel()

        val cur = _state.value
        if (userInitiatedDisconnect || !cur.autoReconnect || reconnectAttempt >= 4) {
            updateState(cur.copy(linkState = BleLinkState.DISCONNECTED, connectedAddress = null, statusMessage = "Disconnected"))
            return
        }

        reconnectAttempt++
        val delayMs = (2_000L shl (reconnectAttempt - 1)).coerceAtMost(12_000L)
        updateState(cur.copy(linkState = BleLinkState.DISCONNECTED, connectedAddress = null, statusMessage = "Reconnecting ($reconnectAttempt/4)..."))
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            val addr = store.getLastDeviceAddress() ?: return@launch
            val name = store.getLastDeviceName() ?: store.getActiveSpec().title
            connectInternal(addr, name, store.getLastVendorId())
        }
    }

    private fun updateState(next: HeadphoneUiState) {
        _state.value = next
        store.saveWidgetSnapshot(
            WidgetSnapshot(
                isConnected = next.linkState == BleLinkState.READY,
                isConnecting = next.linkState == BleLinkState.CONNECTING,
                isHeadwear = next.activeSpec.isHeadwear,
                modelTitle = next.deviceName.ifBlank { next.activeSpec.title },
                batteryText = next.widgetBatteryText,
                batteryLevel = next.effectiveBatteryPercent,
                ancMode = next.ancMode,
                ancScene = next.ancScene,
                ancLevel = next.ancLevel,
                gamingMode = next.gamingMode,
                selectedPresetId = next.selectedPresetId,
                activeEqLabel = next.activeEqLabel,
                hasUnsavedEq = next.hasUnsavedHeadsetEq,
                statusText = when (next.linkState) {
                    BleLinkState.READY -> "Connected"
                    BleLinkState.CONNECTING -> "Connecting..."
                    BleLinkState.SCANNING -> "Scanning..."
                    BleLinkState.DISCONNECTED -> "Tap to connect"
                },
            ),
        )
        EqWidgetProvider.notifyWidgetDataChanged(applicationContext)
        if (next.linkState == BleLinkState.READY) {
            updateNotification("${next.activeSpec.title} • ${next.batteryDisplayText} • ${next.activeEqLabel}")
        }
    }

    private fun addLog(line: String) {
        val trimmed = (listOf(line) + _state.value.logs).take(80)
        _state.value = _state.value.copy(logs = trimmed)
    }

    private fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

    private fun hasConnectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "Headset Companion Link", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Keeps Spigen headset connected for instant Home Screen EQ/ANC/Gaming Widget switching"
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val disconnectIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, HeadphoneBleService::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_headset_overear)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, "Disconnect", disconnectIntent)
            .build()
    }

    private fun ensureForegroundIfPermitted() {
        if (hasConnectPermission()) ensureForeground(_state.value.statusMessage)
    }

    private fun ensureForeground(text: String) {
        if (!hasConnectPermission()) return
        val notification = buildNotification(text)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        }
    }

    private fun updateNotification(text: String) {
        if (!hasConnectPermission()) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun showToastOnMain(message: String) {
        android.os.Handler(mainLooper).post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val CHANNEL_ID = "companion_ble_channel"
        private const val NOTIF_ID = 4102

        const val ACTION_START_CONNECT = "dev.spigenaudio.companion.START_CONNECT"
        const val ACTION_AUTO_CONNECT = "dev.spigenaudio.companion.AUTO_CONNECT"
        const val ACTION_SCAN = "dev.spigenaudio.companion.SCAN"
        const val ACTION_DISCONNECT = "dev.spigenaudio.companion.DISCONNECT"
        const val ACTION_SET_ANC = "dev.spigenaudio.companion.SET_ANC"
        const val ACTION_APPLY_EQ = "dev.spigenaudio.companion.APPLY_EQ"
        const val ACTION_TOGGLE_GAMING = "dev.spigenaudio.companion.TOGGLE_GAMING"
        const val ACTION_IMPORT_EQ = "dev.spigenaudio.companion.IMPORT_EQ"
        const val ACTION_REFRESH = "dev.spigenaudio.companion.REFRESH"

        const val EXTRA_ADDRESS = "addr"
        const val EXTRA_NAME = "name"
        const val EXTRA_VENDOR_ID = "vendor_id"
        const val EXTRA_AUTO_CONNECT = "auto_connect"
        const val EXTRA_ANC_MODE = "anc_mode"
        const val EXTRA_ANC_SCENE = "anc_scene"
        const val EXTRA_CYCLE_LEVEL = "cycle_level"
        const val EXTRA_PRESET_ID = "preset_id"

        @Volatile
        var instance: HeadphoneBleService? = null
            private set

        private val _state = MutableStateFlow(HeadphoneUiState())
        val stateFlow: StateFlow<HeadphoneUiState> = _state.asStateFlow()

        fun sendCommandIntent(context: Context, intent: Intent) {
            intent.setClass(context, HeadphoneBleService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { ContextCompat.startForegroundService(context, intent) }
                    .onFailure { context.startService(intent) }
            } else {
                context.startService(intent)
            }
        }
    }
}
