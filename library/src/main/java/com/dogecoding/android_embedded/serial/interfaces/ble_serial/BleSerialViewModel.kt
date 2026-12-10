package com.dogecoding.android_embedded.serial.interfaces.ble_serial

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.dogecoding.android_embedded.serial.interfaces.ble_serial.manager.AbstractBleSerialManager
import com.dogecoding.android_embedded.serial.interfaces.ble_serial.manager.managers.NusBleSerialManager
import com.dogecoding.android_embedded.serial.interfaces.ble_serial.manager.managers.Vollgo6328SerialManager
import com.dogecoding.android_embedded.serial.interfaces.ble_serial.preferences.BleSerialPreferences

@SuppressLint("MissingPermission")
class BleSerialViewModel(application: Application) : AndroidViewModel(application) {

    private val preferences = BleSerialPreferences(application)

    enum class ConnectionState {
        DISCONNECTED, CONNECTING, CONNECTED
    }

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        val bluetoothManager =
            application.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothManager.adapter
    }

    private val _discoveredDevices = MutableLiveData<List<BluetoothDevice>>(emptyList())
    val discoveredDevices: LiveData<List<BluetoothDevice>> = _discoveredDevices

    private val _isScanning = MutableLiveData(false)
    val isScanning: LiveData<Boolean> = _isScanning

    private val _connectedDevice = MutableLiveData<BluetoothDevice?>(null)
    val connectedDevice: LiveData<BluetoothDevice?> = _connectedDevice

    private val _connectionState = MutableLiveData(ConnectionState.DISCONNECTED)
    val connectionState: LiveData<ConnectionState> = _connectionState

    private val _rssi = MutableLiveData<Int?>(null)
    val rssi: LiveData<Int?> = _rssi

    private val _isBluetoothEnabled = MutableLiveData<Boolean>(bluetoothAdapter?.isEnabled == true)
    val isBluetoothEnabled: LiveData<Boolean> = _isBluetoothEnabled

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                val enabled = state == BluetoothAdapter.STATE_ON
                _isBluetoothEnabled.postValue(enabled)
                if (!enabled) {
                    stopScan()
                } else {
                    if (isPersistentScan && _connectionState.value == ConnectionState.DISCONNECTED && _connectedDevice.value == null) {
                        scanCycleCount = 0
                        handler.removeCallbacks(scanCycleRunnable)
                        handler.post(scanCycleRunnable)
                    }
                }
            }
        }
    }

    init {
        try {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                application.registerReceiver(bluetoothStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                application.registerReceiver(bluetoothStateReceiver, filter)
            }
        } catch (e: Exception) {
            Log.e("BleScan", "Error registering bluetoothStateReceiver: ${e.message}")
        }
    }

    private var bleSerial: BleSerial<*>? = null
    val currentBleSerial: BleSerial<*>? get() = bleSerial

    private val handler = Handler(Looper.getMainLooper())

    private var isPersistentScan: Boolean = false
    private var scanCycleCount: Int = 0
    private var activeFilters: List<ScanFilter> = emptyList()

    private val scanCycleRunnable = Runnable { runScanCycle() }
    private val stopScanWindowRunnable = Runnable { stopScanWindow() }

    private val rssiRunnable = object : Runnable {
        override fun run() {
            bleSerial?.requestRssi()
            handler.postDelayed(this, RSSI_UPDATE_INTERVAL)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val savedAddress = getLastDeviceAddress()
            val isSavedDevice = savedAddress != null && device.address.equals(savedAddress, ignoreCase = true)

            if (isSavedDevice || device.name != null) {
                val currentList = _discoveredDevices.value ?: emptyList()
                if (currentList.none { it.address == device.address }) {
                    Log.d("BleScan", "Found device: ${device.name ?: "SavedDevice"} [${device.address}]")
                    _discoveredDevices.postValue(currentList + device)
                }
            }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            val savedAddress = getLastDeviceAddress()
            val currentList = _discoveredDevices.value ?: emptyList()
            val newDevices = results.map { it.device }
                .filter { dev ->
                    val isSaved = savedAddress != null && dev.address.equals(savedAddress, ignoreCase = true)
                    (isSaved || dev.name != null) && currentList.none { existing -> existing.address == dev.address }
                }
            if (newDevices.isNotEmpty()) {
                _discoveredDevices.postValue(currentList + newDevices)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e("BleScan", "Scan failed with error: $errorCode")
            _isScanning.postValue(false)
            handler.removeCallbacks(stopScanWindowRunnable)
            if (isPersistentScan && errorCode != SCAN_FAILED_ALREADY_STARTED) {
                handler.removeCallbacks(scanCycleRunnable)
                handler.postDelayed(scanCycleRunnable, 10_000L)
            }
        }
    }

    fun startScan(filters: List<ScanFilter> = listOf(), persistent: Boolean = true) {
        activeFilters = filters
        isPersistentScan = persistent
        scanCycleCount = 0
        handler.removeCallbacks(scanCycleRunnable)
        handler.removeCallbacks(stopScanWindowRunnable)

        _discoveredDevices.value = emptyList()
        runScanCycle()
    }

    private fun stopActiveScannerOnly() {
        handler.removeCallbacks(stopScanWindowRunnable)
        if (_isScanning.value == true) {
            try {
                bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
            } catch (e: Exception) {
                Log.e("BleScan", "Error stopping BLE scan: ${e.message}")
            }
            _isScanning.postValue(false)
        }
    }

    private fun runScanCycle() {
        if (_connectionState.value == ConnectionState.CONNECTED || _connectionState.value == ConnectionState.CONNECTING) {
            stopActiveScannerOnly()
            return
        }

        if (bluetoothAdapter?.isEnabled != true) {
            _isBluetoothEnabled.postValue(false)
            _isScanning.postValue(false)
            return
        }

        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            _isScanning.postValue(false)
            return
        }

        // Determine scan mode and active duration based on cycle count:
        // Cycle 0: Low Latency initial scan (10s active scan)
        // Cycle 1..3: Balanced scan (8s active scan, 5s pause)
        // Cycle >= 4: Low Power persistent scan (8s active scan, 10s pause)
        val scanMode = when {
            scanCycleCount == 0 -> ScanSettings.SCAN_MODE_LOW_LATENCY
            scanCycleCount < 4 -> ScanSettings.SCAN_MODE_BALANCED
            else -> ScanSettings.SCAN_MODE_LOW_POWER
        }

        val scanDurationMs = when {
            scanCycleCount == 0 -> INITIAL_SCAN_DURATION
            else -> BACKOFF_SCAN_DURATION
        }

        val settings = ScanSettings.Builder().setScanMode(scanMode).build()

        try {
            if (_isScanning.value != true) {
                _isScanning.value = true
                scanner.startScan(activeFilters, settings, scanCallback)
                Log.d("BleScan", "Started scan cycle #$scanCycleCount (mode=$scanMode)")
            }
        } catch (e: Exception) {
            Log.e("BleScan", "Error starting BLE scan: ${e.message}")
            _isScanning.postValue(false)
            if (isPersistentScan) {
                handler.postDelayed(scanCycleRunnable, 10_000L)
            }
            return
        }

        scanCycleCount++
        handler.removeCallbacks(stopScanWindowRunnable)
        handler.postDelayed(stopScanWindowRunnable, scanDurationMs)
    }

    private fun stopScanWindow() {
        stopActiveScannerOnly()

        if ((isPersistentScan || !getLastDeviceAddress().isNullOrEmpty()) &&
            _connectionState.value == ConnectionState.DISCONNECTED &&
            _connectedDevice.value == null
        ) {
            val pauseDurationMs = when {
                scanCycleCount == 1 -> 3_000L
                scanCycleCount < 4 -> 5_000L
                else -> 10_000L
            }
            Log.d("BleScan", "Scheduling next scan cycle in ${pauseDurationMs}ms (cycle #$scanCycleCount)")
            handler.removeCallbacks(scanCycleRunnable)
            handler.postDelayed(scanCycleRunnable, pauseDurationMs)
        }
    }

    fun stopScan() {
        isPersistentScan = false
        scanCycleCount = 0
        handler.removeCallbacks(scanCycleRunnable)
        handler.removeCallbacks(stopScanWindowRunnable)
        if (_isScanning.value == true) {
            try {
                bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
            } catch (e: Exception) {
                Log.e("BleScan", "Error stopping BLE scan: ${e.message}")
            }
            _isScanning.postValue(false)
        }
    }

    private fun updateState() {
        val isConnected = bleSerial?.isConnected() ?: false
        val isConnecting = bleSerial?.isConnecting() ?: false

        val newState = when {
            isConnected -> ConnectionState.CONNECTED
            isConnecting -> ConnectionState.CONNECTING
            else -> ConnectionState.DISCONNECTED
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            _connectionState.value = newState
        } else {
            _connectionState.postValue(newState)
        }

        if (isConnected) {
            startRssiUpdates()
        } else {
            stopRssiUpdates()
            _rssi.postValue(null)
            if (!isConnecting) {
                _discoveredDevices.postValue(emptyList())
            }
        }
    }

    private fun startRssiUpdates() {
        handler.removeCallbacks(rssiRunnable)
        handler.post(rssiRunnable)
    }

    private fun stopRssiUpdates() {
        handler.removeCallbacks(rssiRunnable)
    }

    fun connect(device: BluetoothDevice, remember: Boolean = false): BleSerial<*> {
        if (remember) {
            preferences.saveLastDeviceAddress(device.address)
        }
        val manager = createManager(device)
        return connect(device, manager)
    }

    fun getLastDeviceAddress(): String? = preferences.getLastDeviceAddress()

    fun clearSavedDevice() = preferences.clearDevice()

    fun <T : AbstractBleSerialManager> connect(
        device: BluetoothDevice,
        manager: T
    ): BleSerial<T> {
        // Clean up any existing connection
        if (bleSerial != null) {
            val oldSerial = bleSerial
            bleSerial = null
            oldSerial?.disconnect()
        }

        val newBleSerial = BleSerial(
            device = device,
            manager = manager,
            onStateChanged = { _, _ -> updateState() },
            onRssiChanged = { rssi -> _rssi.postValue(rssi) },
            onDisconnectedCallback = {
                if (_connectedDevice.value?.address == device.address) {
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        _connectedDevice.value = null
                    } else {
                        _connectedDevice.postValue(null)
                    }
                    bleSerial = null
                    updateState()

                    // Automatically resume scanning after disconnect
                    if (isPersistentScan || !getLastDeviceAddress().isNullOrEmpty()) {
                        handler.removeCallbacks(scanCycleRunnable)
                        handler.postDelayed({
                            if (_connectedDevice.value == null && _connectionState.value == ConnectionState.DISCONNECTED) {
                                startScan(activeFilters, persistent = true)
                            }
                        }, 1000L)
                    }
                }
            }
        )

        bleSerial = newBleSerial
        if (Looper.myLooper() == Looper.getMainLooper()) {
            _connectedDevice.value = device
        } else {
            _connectedDevice.postValue(device)
        }
        updateState()

        return newBleSerial
    }

    private fun createManager(device: BluetoothDevice): AbstractBleSerialManager {
        val uuids = device.uuids
        val name = device.name

        return if (uuids?.any { it.uuid == NusBleSerialManager.NUS_SERVICE_UUID } == true ||
            name?.contains("UART", ignoreCase = true) == true ||
            name?.contains("Nordic", ignoreCase = true) == true) {
            NusBleSerialManager(getApplication())
        } else {
            Vollgo6328SerialManager(getApplication())
        }
    }

    fun disconnect() {
        stopScan()
        bleSerial?.disconnect()
        bleSerial = null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            _connectedDevice.value = null
        } else {
            _connectedDevice.postValue(null)
        }
        updateState()
    }

    override fun onCleared() {
        super.onCleared()
        try {
            getApplication<Application>().unregisterReceiver(bluetoothStateReceiver)
        } catch (_: Exception) {}
        disconnect()
    }

    companion object {
        private const val INITIAL_SCAN_DURATION: Long = 10000
        private const val BACKOFF_SCAN_DURATION: Long = 8000
        private const val RSSI_UPDATE_INTERVAL: Long = 2000
    }
}
