package com.attendance.prototype

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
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
import android.os.Build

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
            .setConnectable(false)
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

class BleBeaconScanner(context: Context) {
    private val btAdapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val scanner: BluetoothLeScanner?
        get() = btAdapter?.bluetoothLeScanner

    @Volatile var lastCapturedBleHex: String = ""
    @Volatile var lastCapturedBleRssi: Int? = null
    @Volatile var lastCapturedBleAtMs: Long = 0L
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
        return if (lastCapturedBleHex.isNotEmpty() &&
            System.currentTimeMillis() - lastCapturedBleAtMs <= maxAgeMs
        ) {
            lastCapturedBleHex to lastCapturedBleRssi
        } else {
            "" to null
        }
    }

    fun isTeacherNearby(maxAgeMs: Long = 20_000L): Boolean {
        return lastCapturedBleHex.isNotEmpty() &&
            System.currentTimeMillis() - lastCapturedBleAtMs <= maxAgeMs
    }
}
