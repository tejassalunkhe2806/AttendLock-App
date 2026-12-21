package com.attendance.prototype

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.random.Random

object BleConstants {
    val RECEIPT_SERVICE_UUID: UUID = UUID.fromString("a1b2c3d4-0001-4000-8000-00805f9b34fb")
    val RECEIPT_CHAR_UUID: UUID = UUID.fromString("a1b2c3d4-0002-4000-8000-00805f9b34fb")
}

class BleBeaconAdvertiser(context: Context) {
    private val btAdapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val advertiser: BluetoothLeAdvertiser?
        get() = btAdapter?.bluetoothLeAdvertiser

    var onAdvertiseSuccess: (() -> Unit)? = null
    var onAdvertiseFailure: ((Int) -> Unit)? = null

    private val callback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            onAdvertiseSuccess?.invoke()
        }

        override fun onStartFailure(errorCode: Int) {
            onAdvertiseFailure?.invoke(errorCode)
        }
    }

    @SuppressLint("MissingPermission")
    fun updateToken(bleBytes16: ByteArray) {
        val adv = advertiser
        if (adv == null) {
            onAdvertiseFailure?.invoke(AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED)
            return
        }
        try {
            adv.stopAdvertising(callback)
        } catch (_: Exception) {}

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addManufacturerData(0xFFFF, bleBytes16)
            .build()

        try {
            adv.startAdvertising(settings, data, callback)
        } catch (_: Exception) {
            onAdvertiseFailure?.invoke(AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR)
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        try {
            advertiser?.stopAdvertising(callback)
        } catch (_: Exception) {}
    }
}

class TeacherReceiptGattServer(private val context: Context) {
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private var gattServer: BluetoothGattServer? = null
    private val buffers = ConcurrentHashMap<String, StringBuilder>()
    @Volatile var isRunning: Boolean = false
        private set

    var onReceiptReceived: ((String) -> Unit)? = null

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
            val addr = device?.address ?: return
            if (newState == BluetoothProfile.STATE_CONNECTED || newState == BluetoothProfile.STATE_DISCONNECTED) {
                buffers.remove(addr)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice?,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic?,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            val addr = device?.address ?: return
            if (characteristic?.uuid != BleConstants.RECEIPT_CHAR_UUID) {
                if (responseNeeded) {
                    try {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null)
                    } catch (_: Exception) {}
                }
                return
            }

            if (value != null && value.isNotEmpty()) {
                val chunk = String(value, Charsets.UTF_8)
                val buf = buffers[addr] ?: StringBuilder().let { created ->
                    buffers.putIfAbsent(addr, created) ?: created
                }
                synchronized(buf) {
                    if (buf.length + chunk.length > 4096) {
                        buf.setLength(0)
                    }
                    buf.append(chunk)
                    while (true) {
                        val nl = buf.indexOf('\n')
                        if (nl < 0) break
                        val line = buf.substring(0, nl).trim()
                        buf.delete(0, nl + 1)
                        if (line.isNotEmpty()) {
                            onReceiptReceived?.invoke(line)
                        }
                    }
                }
            }

            if (responseNeeded) {
                try {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                } catch (_: Exception) {}
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (isRunning && gattServer != null) return true
        if (btManager.adapter?.isEnabled != true) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return try {
            val server = btManager.openGattServer(context.applicationContext, gattCallback) ?: return false
            val service = BluetoothGattService(
                BleConstants.RECEIPT_SERVICE_UUID,
                BluetoothGattService.SERVICE_TYPE_PRIMARY
            )
            val char = BluetoothGattCharacteristic(
                BleConstants.RECEIPT_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            service.addCharacteristic(char)
            server.addService(service)
            gattServer = server
            isRunning = true
            true
        } catch (e: Exception) {
            Log.e("ReceiptGattServer", "Failed to start GATT server: ${e.message}")
            isRunning = false
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        isRunning = false
        buffers.clear()
        try {
            gattServer?.clearServices()
            gattServer?.close()
        } catch (_: Exception) {}
        gattServer = null
    }
}

class BleBeaconScanner(context: Context) {
    private val btAdapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val scanner: BluetoothLeScanner?
        get() = btAdapter?.bluetoothLeScanner

    @Volatile var lastCapturedBleHex: String = ""
    @Volatile var lastCapturedBleRssi: Int? = null
    @Volatile var lastCapturedBleAtMs: Long = 0L
    @Volatile var lastCapturedDevice: BluetoothDevice? = null
    @Volatile private var isScanning: Boolean = false

    var onBeaconDetected: (() -> Unit)? = null
    var onScanFailed: ((Int) -> Unit)? = null

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val bytes = result.scanRecord?.getManufacturerSpecificData(0xFFFF) ?: return
            if (bytes.size >= 16) {
                lastCapturedBleHex = bytes.copyOfRange(0, 16).joinToString("") { "%02x".format(it) }
                lastCapturedBleRssi = result.rssi
                lastCapturedBleAtMs = System.currentTimeMillis()
                lastCapturedDevice = result.device
                onBeaconDetected?.invoke()
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            onScanFailed?.invoke(errorCode)
        }
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (btAdapter?.isEnabled != true) {
            isScanning = false
            return false
        }
        if (isScanning) return true
        val sc = scanner ?: return false
        val filter = ScanFilter.Builder()
            .setManufacturerData(0xFFFF, ByteArray(16), ByteArray(16))
            .build()
        val settingsBuilder = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            settingsBuilder
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
        }
        return try {
            sc.startScan(listOf(filter), settingsBuilder.build(), scanCallback)
            isScanning = true
            true
        } catch (_: Exception) {
            isScanning = false
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        isScanning = false
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {}
    }

    fun getFreshBleHex(maxAgeMs: Long = 25_000L): Pair<String, Int?> {
        val (hex, rssi, _) = getFreshBleCapture(maxAgeMs)
        return hex to rssi
    }

    fun getFreshBleCapture(maxAgeMs: Long = 25_000L): Triple<String, Int?, BluetoothDevice?> {
        return if (lastCapturedBleHex.isNotEmpty() &&
            System.currentTimeMillis() - lastCapturedBleAtMs <= maxAgeMs
        ) {
            Triple(lastCapturedBleHex, lastCapturedBleRssi, lastCapturedDevice)
        } else {
            Triple("", null, null)
        }
    }

    fun isTeacherNearby(maxAgeMs: Long = 20_000L): Boolean {
        return lastCapturedBleHex.isNotEmpty() &&
            System.currentTimeMillis() - lastCapturedBleAtMs <= maxAgeMs
    }
}

object StudentReceiptGattClient {
    private val mainHandler = Handler(Looper.getMainLooper())

    suspend fun sendReceipt(context: Context, device: BluetoothDevice, receiptLine: String): Boolean {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val payload = (receiptLine.trimEnd('\n') + "\n").toByteArray(Charsets.UTF_8)
        for (attempt in 0 until 2) {
            delay(Random.nextLong(100L, 600L))
            val ok = withTimeoutOrNull(8_000L) {
                writeOnce(appCtx, device, payload)
            } ?: false
            if (ok) return true
            Log.w("ReceiptGattClient", "GATT send attempt ${attempt + 1} failed")
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeOnce(
        context: Context,
        device: BluetoothDevice,
        payload: ByteArray
    ): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val finished = AtomicBoolean(false)
            val discoveryStarted = AtomicBoolean(false)
            val mtuPayloadCap = AtomicInteger(20)
            var gattRef: BluetoothGatt? = null
            var targetChar: BluetoothGattCharacteristic? = null
            var chunks: List<ByteArray> = emptyList()
            var nextChunkIdx = 0

            fun cleanup() {
                val g = gattRef
                gattRef = null
                if (g != null) {
                    mainHandler.post {
                        try { g.disconnect() } catch (_: Exception) {}
                        try { g.close() } catch (_: Exception) {}
                    }
                }
            }

            fun finish(result: Boolean) {
                if (finished.compareAndSet(false, true)) {
                    cleanup()
                    if (cont.isActive) cont.resume(result)
                }
            }

            fun sendNextChunk(gatt: BluetoothGatt) {
                if (finished.get()) return
                val ch = targetChar ?: run { finish(false); return }
                if (nextChunkIdx >= chunks.size) {
                    finish(true)
                    return
                }
                val chunk = chunks[nextChunkIdx++]
                val started = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeCharacteristic(ch, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        @Suppress("DEPRECATION")
                        ch.value = chunk
                        @Suppress("DEPRECATION")
                        gatt.writeCharacteristic(ch)
                    }
                } catch (_: Exception) {
                    false
                }
                if (!started) finish(false)
            }

            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    if (finished.get()) return
                    if (status != BluetoothGatt.GATT_SUCCESS && newState != BluetoothProfile.STATE_CONNECTED) {
                        finish(false)
                        return
                    }
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        try {
                            gatt.requestMtu(512)
                        } catch (_: Exception) {
                            if (discoveryStarted.compareAndSet(false, true)) {
                                gatt.discoverServices()
                            }
                        }
                        mainHandler.postDelayed({
                            if (!finished.get() && discoveryStarted.compareAndSet(false, true)) {
                                try { gatt.discoverServices() } catch (_: Exception) { finish(false) }
                            }
                        }, 1200L)
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        finish(false)
                    }
                }

                override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        mtuPayloadCap.set((mtu - 3).coerceIn(20, 480))
                    }
                    if (!finished.get() && discoveryStarted.compareAndSet(false, true)) {
                        try { gatt.discoverServices() } catch (_: Exception) { finish(false) }
                    }
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    if (finished.get()) return
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        finish(false)
                        return
                    }
                    val service = gatt.getService(BleConstants.RECEIPT_SERVICE_UUID)
                    val ch = service?.getCharacteristic(BleConstants.RECEIPT_CHAR_UUID)
                    if (ch == null) {
                        finish(false)
                        return
                    }
                    targetChar = ch
                    val step = mtuPayloadCap.get().coerceIn(20, 480)
                    val list = mutableListOf<ByteArray>()
                    var i = 0
                    while (i < payload.size) {
                        val end = (i + step).coerceAtMost(payload.size)
                        list.add(payload.copyOfRange(i, end))
                        i = end
                    }
                    chunks = list
                    nextChunkIdx = 0
                    sendNextChunk(gatt)
                }

                override fun onCharacteristicWrite(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        sendNextChunk(gatt)
                    } else {
                        finish(false)
                    }
                }
            }

            cont.invokeOnCancellation {
                finished.set(true)
                cleanup()
            }

            try {
                gattRef = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                if (gattRef == null) finish(false)
            } catch (_: Exception) {
                finish(false)
            }
        }
    }
}