package com.scplaytw.thecamcar

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

enum class BleConnectionState(val displayName: String) {
    DISCONNECTED("未連線"),
    SCANNING("掃描中"),
    CONNECTING("連線中"),
    CONNECTED("已連線"),
    DISCONNECTED_FAILED("已斷線")
}

@SuppressLint("MissingPermission")
class BleCarController(private val context: Context) {

    companion object {
        private const val TAG = "BleCarController"
        private const val TARGET_DEVICE_NAME = "33PicoCar"
        private const val SEND_INTERVAL_MS = 50L // 20Hz
    }

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        manager?.adapter
    }

    private val _connectionState = MutableStateFlow(BleConnectionState.DISCONNECTED)
    val connectionState: StateFlow<BleConnectionState> = _connectionState.asStateFlow()

    private var bluetoothGatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile
    private var currentThrottle: Float = 0.0f

    @Volatile
    private var currentSteer: Float = 0.0f

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var sendJob: Job? = null
    private val handler = Handler(Looper.getMainLooper())
    private var scanTimeoutRunnable: Runnable? = null

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val device = result?.device ?: return
            val name = device.name ?: result.scanRecord?.deviceName
            Log.d(TAG, "Discovered device: $name (${device.address})")

            if (name != null && name.contains(TARGET_DEVICE_NAME, ignoreCase = true)) {
                stopScan()
                connectToDevice(device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Scan failed with error code: $errorCode")
            _connectionState.value = BleConnectionState.DISCONNECTED_FAILED
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            Log.d(TAG, "onConnectionStateChange: status=$status, newState=$newState")
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                _connectionState.value = BleConnectionState.CONNECTING
                Log.d(TAG, "Connected to GATT server. Discovering services...")
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.w(TAG, "Disconnected from GATT server.")
                stopSendingLoop()
                writeCharacteristic = null
                _connectionState.value = BleConnectionState.DISCONNECTED_FAILED
                gatt.close()
                bluetoothGatt = null
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "Services discovered. Searching for writable characteristic...")
                var targetChar: BluetoothGattCharacteristic? = null

                for (service in gatt.services) {
                    for (char in service.characteristics) {
                        val props = char.properties
                        val canWriteNoResp = (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                        val canWrite = (props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                        if (canWriteNoResp || canWrite) {
                            targetChar = char
                            break
                        }
                    }
                    if (targetChar != null) break
                }

                if (targetChar != null) {
                    writeCharacteristic = targetChar
                    Log.i(TAG, "Found target write characteristic: ${targetChar.uuid}")
                    _connectionState.value = BleConnectionState.CONNECTED
                    startSendingLoop()
                } else {
                    Log.e(TAG, "No writable characteristic found!")
                    disconnect()
                }
            } else {
                Log.e(TAG, "onServicesDiscovered received status: $status")
                disconnect()
            }
        }
    }

    fun startScanAndConnect() {
        if (bluetoothAdapter == null || !bluetoothAdapter!!.isEnabled) {
            Log.e(TAG, "Bluetooth is not enabled or available")
            _connectionState.value = BleConnectionState.DISCONNECTED_FAILED
            return
        }

        if (_connectionState.value == BleConnectionState.SCANNING || _connectionState.value == BleConnectionState.CONNECTING) {
            return
        }

        disconnect() // Clean up any existing connection

        _connectionState.value = BleConnectionState.SCANNING
        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            Log.e(TAG, "BluetoothLeScanner is null")
            _connectionState.value = BleConnectionState.DISCONNECTED_FAILED
            return
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        try {
            Log.d(TAG, "Starting BLE scan for $TARGET_DEVICE_NAME...")
            scanner.startScan(null, settings, scanCallback)

            // Set 12-second timeout
            scanTimeoutRunnable = Runnable {
                if (_connectionState.value == BleConnectionState.SCANNING) {
                    Log.w(TAG, "BLE scan timeout")
                    stopScan()
                    _connectionState.value = BleConnectionState.DISCONNECTED_FAILED
                }
            }
            handler.postDelayed(scanTimeoutRunnable!!, 12000L)
        } catch (e: Exception) {
            Log.e(TAG, "Error starting BLE scan", e)
            _connectionState.value = BleConnectionState.DISCONNECTED_FAILED
        }
    }

    private fun stopScan() {
        scanTimeoutRunnable?.let { handler.removeCallbacks(it) }
        scanTimeoutRunnable = null
        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping BLE scan", e)
        }
    }

    private fun connectToDevice(device: BluetoothDevice) {
        _connectionState.value = BleConnectionState.CONNECTING
        Log.d(TAG, "Connecting to ${device.name} (${device.address})...")
        bluetoothGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    fun updateControl(throttle: Float, steer: Float) {
        currentThrottle = throttle.coerceIn(-1.0f, 1.0f)
        currentSteer = steer.coerceIn(-1.0f, 1.0f)
    }

    fun zeroControl() {
        currentThrottle = 0.0f
        currentSteer = 0.0f
        sendZeroCommandImmediately()
    }

    private fun sendZeroCommandImmediately() {
        val gatt = bluetoothGatt ?: return
        val char = writeCharacteristic ?: return
        val payload = "0.00,0.00\n".toByteArray(Charsets.UTF_8)
        writePayload(gatt, char, payload)
    }

    private fun startSendingLoop() {
        stopSendingLoop()
        sendJob = scope.launch {
            Log.d(TAG, "Starting 20Hz control sending loop.")
            while (isActive && _connectionState.value == BleConnectionState.CONNECTED) {
                val gatt = bluetoothGatt
                val char = writeCharacteristic
                if (gatt != null && char != null) {
                    val commandStr = String.format(Locale.US, "%.2f,%.2f\n", currentThrottle, currentSteer)
                    val payload = commandStr.toByteArray(Charsets.UTF_8)
                    writePayload(gatt, char, payload)
                }
                delay(SEND_INTERVAL_MS)
            }
        }
    }

    private fun stopSendingLoop() {
        sendJob?.cancel()
        sendJob = null
    }

    private fun writePayload(
        gatt: BluetoothGatt,
        char: BluetoothGattCharacteristic,
        payload: ByteArray
    ) {
        try {
            val props = char.properties
            val writeType = if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(char, payload, writeType)
            } else {
                @Suppress("DEPRECATION")
                char.value = payload
                @Suppress("DEPRECATION")
                char.writeType = writeType
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(char)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write characteristic", e)
        }
    }

    fun disconnect() {
        stopScan()
        stopSendingLoop()
        zeroControl()

        bluetoothGatt?.let { gatt ->
            try {
                gatt.disconnect()
                gatt.close()
            } catch (e: Exception) {
                Log.e(TAG, "Error disconnecting GATT", e)
            }
        }
        bluetoothGatt = null
        writeCharacteristic = null
        _connectionState.value = BleConnectionState.DISCONNECTED
    }

    fun onPause() {
        zeroControl()
    }
}
