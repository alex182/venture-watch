package com.venturewatch.transport.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattConnectionSettings
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import com.venturewatch.protocol.WatchGatt
import java.util.UUID
import java.util.concurrent.Executors

/**
 * [GattClient] on Android's BluetoothGatt. Callers must hold BLUETOOTH_CONNECT (Android 12+);
 * the app checks it before connecting. Calls are made only from the transport's queue.
 */
@SuppressLint("MissingPermission")
class AndroidGattClient(private val context: Context, address: String, private val onEvent: (GattEvent) -> Unit) :
    GattClient {
    private val adapter: BluetoothAdapter =
        requireNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter) {
            "No Bluetooth on this device"
        }
    private val device: BluetoothDevice = adapter.getRemoteDevice(address)
    private var gatt: BluetoothGatt? = null
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            onEvent(
                GattEvent.ConnectionChanged(
                    status,
                    newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS
                )
            )
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = onEvent(GattEvent.ServicesDiscovered(status))

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = onEvent(GattEvent.MtuChanged(mtu, status))

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) = onEvent(GattEvent.CharacteristicRead(c.uuid, value, status))

        @Deprecated("Android 12 and lower")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                onEvent(GattEvent.CharacteristicRead(c.uuid, c.value ?: ByteArray(0), status))
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            onEvent(GattEvent.CharacteristicWrite(c.uuid, status))

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
            onEvent(GattEvent.DescriptorWrite(d.characteristic.uuid, d.uuid, status))

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) =
            onEvent(GattEvent.Notification(c.uuid, value))

        @Deprecated("Android 12 and lower")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                onEvent(GattEvent.Notification(c.uuid, c.value?.copyOf() ?: ByteArray(0)))
            }
        }
    }

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val d = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            if (d?.address != device.address) return
            val s = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
            onEvent(
                GattEvent.BondStateChanged(
                    bonded = s == BluetoothDevice.BOND_BONDED,
                    bonding =
                        s == BluetoothDevice.BOND_BONDING
                )
            )
        }
    }
    private var receiverRegistered = false

    override fun connect(): Boolean {
        ContextCompat.registerReceiver(
            context,
            bondReceiver,
            IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED
        )
        receiverRegistered = true
        gatt = if (Build.VERSION.SDK_INT >= 37) {
            // Android 17 replaces connectGatt(Context, autoConnect, ...) with connection settings.
            val settings = BluetoothGattConnectionSettings.Builder()
                .setTransport(BluetoothDevice.TRANSPORT_LE)
                .setAutoConnectEnabled(false)
                .setAutomaticMtuEnabled(false)
                .build()
            device.connectGatt(settings, callbackExecutor, callback)
        } else {
            @Suppress("DEPRECATION") // deprecated only from API 37, where the branch above is used
            device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        }
        return gatt != null
    }

    private fun characteristic(uuid: UUID): BluetoothGattCharacteristic? =
        gatt?.getService(WatchGatt.SERVICE)?.getCharacteristic(uuid)

    override fun discoverServices() = gatt?.discoverServices() == true

    override fun hasCharacteristic(uuid: UUID) = characteristic(uuid) != null

    override fun requestMtu(mtu: Int) = gatt?.requestMtu(mtu) == true

    override fun readCharacteristic(uuid: UUID): Boolean {
        val c = characteristic(uuid) ?: return false
        return gatt?.readCharacteristic(c) == true
    }

    override fun writeCharacteristic(uuid: UUID, value: ByteArray, withResponse: Boolean): Int {
        val g = gatt ?: return -1
        val c = characteristic(uuid) ?: return -1
        val type = if (withResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(c, value, type)
        } else {
            @Suppress("DEPRECATION")
            c.writeType = type
            @Suppress("DEPRECATION")
            c.value = value
            @Suppress("DEPRECATION")
            if (g.writeCharacteristic(c)) GattClient.GATT_SUCCESS else -1
        }
    }

    override fun enableNotifications(uuid: UUID): Int {
        val g = gatt ?: return -1
        val c = characteristic(uuid) ?: return -1
        if (!g.setCharacteristicNotification(c, true)) return -1
        val d = c.getDescriptor(GattClient.CCCD) ?: return -1
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(d, value)
        } else {
            @Suppress("DEPRECATION")
            d.value = value
            @Suppress("DEPRECATION")
            if (g.writeDescriptor(d)) GattClient.GATT_SUCCESS else -1
        }
    }

    override fun createBond() = device.bondState == BluetoothDevice.BOND_BONDED || device.createBond()

    override fun isBonded() = device.bondState == BluetoothDevice.BOND_BONDED

    override fun disconnect() {
        gatt?.disconnect()
    }

    override fun close() {
        gatt?.close()
        gatt = null
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(bondReceiver)
            } catch (_: IllegalArgumentException) {
                // already unregistered
            }
            receiverRegistered = false
        }
        callbackExecutor.shutdown()
    }
}

/** [GattFactory] for real devices. */
class AndroidGattFactory(private val context: Context) : GattFactory {
    override fun create(address: String, onEvent: (GattEvent) -> Unit): GattClient =
        AndroidGattClient(context.applicationContext, address, onEvent)
}
