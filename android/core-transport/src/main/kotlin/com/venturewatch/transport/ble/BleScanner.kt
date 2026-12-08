package com.venturewatch.transport.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import com.venturewatch.protocol.WatchGatt
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/** One advertising watch seen during a scan. */
data class ScanHit(val address: String, val name: String?, val rssi: Int)

class BluetoothOffException : Exception("Bluetooth is off")

class ScanFailedException(val code: Int) : Exception("Scan failed (code $code)")

/**
 * Scans for watches advertising the Venture Watch service UUID (docs/protocol.md §2).
 * The caller must hold BLUETOOTH_SCAN (Android 12+) or location (Android 11 and lower).
 */
class BleScanner(private val context: Context) {
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter

    val isAvailable: Boolean get() = adapter != null

    val isEnabled: Boolean get() = adapter?.isEnabled == true

    @SuppressLint("MissingPermission")
    fun scan(): Flow<ScanHit> = callbackFlow {
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (scanner == null) {
            close(BluetoothOffException())
            return@callbackFlow
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                trySend(
                    ScanHit(result.device.address, result.scanRecord?.deviceName ?: result.device.name, result.rssi)
                )
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach { onScanResult(0, it) }

            override fun onScanFailed(errorCode: Int) {
                close(ScanFailedException(errorCode))
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(WatchGatt.SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, callback)
        awaitClose {
            try {
                scanner.stopScan(callback)
            } catch (_: IllegalStateException) {
                // Bluetooth was turned off meanwhile
            }
        }
    }
}
