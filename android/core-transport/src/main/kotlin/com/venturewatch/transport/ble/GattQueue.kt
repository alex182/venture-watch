package com.venturewatch.transport.ble

import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A GATT step failed. [reason] is written for the user; [permanent] means retrying
 * cannot help (wrong device, incompatible firmware).
 */
class GattException(val operation: String, val status: Int?, val reason: String, val permanent: Boolean = false) :
    Exception("$operation: $reason")

/**
 * Runs GATT operations one at a time: Android allows only one outstanding operation per
 * connection and silently drops the others. Each operation starts, then waits for the
 * matching [GattEvent] (fed in through [onEvent]) or times out.
 */
class GattQueue(private val client: GattClient, private val timeoutMs: Long = OP_TIMEOUT_MS) {
    private val mutex = Mutex()

    private class Pending(val match: (GattEvent) -> Any?, val result: CompletableDeferred<Any?>)

    @Volatile private var pending: Pending? = null

    /** Feed every event here (from the single event loop). Returns true if it completed the current operation. */
    fun onEvent(event: GattEvent): Boolean {
        val p = pending ?: return false
        val value = p.match(event) ?: return false
        return p.result.complete(value)
    }

    /** Fails the current operation (e.g. the link dropped). */
    fun failPending(reason: String) {
        pending?.result?.completeExceptionally(GattException("pending", null, reason))
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun <T : Any> run(
        name: String,
        start: () -> Boolean,
        match: (GattEvent) -> T?,
        timeoutMs: Long = this.timeoutMs
    ): T = mutex.withLock {
        val p = Pending(match, CompletableDeferred())
        pending = p
        try {
            if (!start()) throw GattException(name, null, "Android refused a Bluetooth request ($name).")
            withTimeoutOrNull(timeoutMs) { p.result.await() } as T?
                ?: throw GattException(name, null, "The watch did not answer ($name).")
        } finally {
            pending = null
        }
    }

    // --- The operations the transport needs ------------------------------------

    suspend fun discoverServices() {
        val status =
            run("discover services", client::discoverServices, { e -> (e as? GattEvent.ServicesDiscovered)?.status })
        if (status != GattClient.GATT_SUCCESS) throw GattException("discover services", status, "status $status")
    }

    /** The MTU Android settled on; null if it did not answer (stay at 23). */
    suspend fun requestMtu(mtu: Int, timeoutMs: Long = MTU_TIMEOUT_MS): Int? = try {
        val e = run("request MTU", { client.requestMtu(mtu) }, { e -> e as? GattEvent.MtuChanged }, timeoutMs)
        if (e.status == GattClient.GATT_SUCCESS) e.mtu else null
    } catch (_: GattException) {
        null
    }

    suspend fun read(uuid: UUID): ByteArray {
        val e =
            run("read $uuid", { client.readCharacteristic(uuid) }, { e ->
                (e as? GattEvent.CharacteristicRead)?.takeIf {
                    it.uuid ==
                        uuid
                }
            })
        if (e.status != GattClient.GATT_SUCCESS) throw GattException("read", e.status, "status ${e.status}")
        return e.value
    }

    suspend fun write(uuid: UUID, value: ByteArray, withResponse: Boolean) {
        var startStatus = GattClient.GATT_SUCCESS
        val status = run(
            "write $uuid",
            {
                startStatus = client.writeCharacteristic(uuid, value, withResponse)
                startStatus == GattClient.GATT_SUCCESS
            },
            { e -> (e as? GattEvent.CharacteristicWrite)?.takeIf { it.uuid == uuid }?.status }
        )
        if (status != GattClient.GATT_SUCCESS) throw GattException("write", status, "status $status")
    }

    suspend fun enableNotifications(uuid: UUID) {
        val status = run(
            "enable notifications",
            { client.enableNotifications(uuid) == GattClient.GATT_SUCCESS },
            { e -> (e as? GattEvent.DescriptorWrite)?.takeIf { it.characteristic == uuid }?.status }
        )
        if (status != GattClient.GATT_SUCCESS) throw GattException("enable notifications", status, "status $status")
    }

    companion object {
        const val OP_TIMEOUT_MS = 5_000L
        const val MTU_TIMEOUT_MS = 2_000L
    }
}
