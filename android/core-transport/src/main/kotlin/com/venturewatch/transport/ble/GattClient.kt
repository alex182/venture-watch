package com.venturewatch.transport.ble

import java.util.UUID

/** Callbacks from one GATT connection, in the order Android delivers them. */
sealed interface GattEvent {
    data class ConnectionChanged(val status: Int, val connected: Boolean) : GattEvent

    data class ServicesDiscovered(val status: Int) : GattEvent

    data class MtuChanged(val mtu: Int, val status: Int) : GattEvent

    class CharacteristicRead(val uuid: UUID, val value: ByteArray, val status: Int) : GattEvent

    data class CharacteristicWrite(val uuid: UUID, val status: Int) : GattEvent

    data class DescriptorWrite(val characteristic: UUID, val descriptor: UUID, val status: Int) : GattEvent

    class Notification(val uuid: UUID, val value: ByteArray) : GattEvent

    data class BondStateChanged(val bonded: Boolean, val bonding: Boolean) : GattEvent
}

/**
 * The parts of [android.bluetooth.BluetoothGatt] the transport uses, so the queue and the
 * connection sequence can be tested without Android. Each start method returns false (or a
 * non-zero status) when Android refused to start the operation; otherwise its result arrives
 * later as a [GattEvent].
 */
interface GattClient {
    /** Starts connecting; [GattEvent.ConnectionChanged] follows. */
    fun connect(): Boolean

    fun discoverServices(): Boolean

    /** After discovery: whether the watch service has this characteristic. */
    fun hasCharacteristic(uuid: UUID): Boolean

    fun requestMtu(mtu: Int): Boolean

    fun readCharacteristic(uuid: UUID): Boolean

    /** Returns [GATT_SUCCESS] when started. */
    fun writeCharacteristic(uuid: UUID, value: ByteArray, withResponse: Boolean): Int

    /** Turns on local delivery of notifications and writes the CCCD. Returns [GATT_SUCCESS] when started. */
    fun enableNotifications(uuid: UUID): Int

    /** Starts bonding if not bonded yet; false if it could not start. */
    fun createBond(): Boolean

    fun isBonded(): Boolean

    fun disconnect()

    /** Releases the connection; no events after this. */
    fun close()

    companion object {
        const val GATT_SUCCESS = 0
        const val GATT_INSUFFICIENT_AUTHENTICATION = 5
        const val GATT_INSUFFICIENT_ENCRYPTION = 15

        /** Android's GATT_AUTH_FAIL / "insufficient authorization" seen on some stacks. */
        const val GATT_AUTH_FAIL = 137

        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        fun needsBonding(status: Int) =
            status == GATT_INSUFFICIENT_AUTHENTICATION || status == GATT_INSUFFICIENT_ENCRYPTION ||
                status == GATT_AUTH_FAIL
    }
}
