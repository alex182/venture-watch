package com.venturewatch.transport.ble

import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class GattQueueTest {
    private val a: UUID = UUID.randomUUID()
    private val b: UUID = UUID.randomUUID()

    /** Records start calls; results are fed by the test through queue.onEvent. */
    private class Recorder : GattClient {
        val started = mutableListOf<String>()
        var refuse = false

        override fun connect() = true.also { started += "connect" }

        override fun discoverServices() = !refuse.also { started += "discover" }

        override fun hasCharacteristic(uuid: UUID) = true

        override fun requestMtu(mtu: Int) = true.also { started += "mtu" }

        override fun readCharacteristic(uuid: UUID) = true.also { started += "read" }

        override fun writeCharacteristic(uuid: UUID, value: ByteArray, withResponse: Boolean) = 0.also {
            started +=
                "write ${value[0]}"
        }

        override fun enableNotifications(uuid: UUID) = 0.also { started += "cccd" }

        override fun createBond() = true

        override fun isBonded() = false

        override fun disconnect() = Unit

        override fun close() = Unit
    }

    @Test
    fun runsOneOperationAtATime() = runTest {
        val gatt = Recorder()
        val q = GattQueue(gatt)
        val w1 = async { q.write(a, byteArrayOf(1), false) }
        val w2 = async { q.write(a, byteArrayOf(2), false) }
        runCurrent()
        assertEquals("second write waits for the first callback", listOf("write 1"), gatt.started)
        assertTrue(q.onEvent(GattEvent.CharacteristicWrite(a, 0)))
        runCurrent()
        assertEquals(listOf("write 1", "write 2"), gatt.started)
        q.onEvent(GattEvent.CharacteristicWrite(a, 0))
        w1.await()
        w2.await()
    }

    @Test
    fun eventsForOtherCharacteristicsDoNotCompleteTheOperation() = runTest {
        val q = GattQueue(Recorder())
        val r = async { q.read(a) }
        runCurrent()
        assertEquals(false, q.onEvent(GattEvent.CharacteristicRead(b, byteArrayOf(9), 0)))
        assertEquals(false, q.onEvent(GattEvent.CharacteristicWrite(a, 0)))
        q.onEvent(GattEvent.CharacteristicRead(a, byteArrayOf(7), 0))
        assertArrayEquals(byteArrayOf(7), r.await())
    }

    @Test
    fun timesOutAndFreesTheQueue() = runTest {
        val gatt = Recorder()
        val q = GattQueue(gatt, timeoutMs = 1_000)
        try {
            q.read(a)
            fail()
        } catch (e: GattException) {
            assertTrue(e.message!!.contains("did not answer"))
        }
        val r = async { q.read(a) }
        runCurrent()
        q.onEvent(GattEvent.CharacteristicRead(a, byteArrayOf(1), 0))
        assertArrayEquals(byteArrayOf(1), r.await())
    }

    @Test
    fun refusedStartAndErrorStatusThrowWithStatus() = runTest {
        val gatt = Recorder().apply { refuse = true }
        val q = GattQueue(gatt)
        try {
            q.discoverServices()
            fail()
        } catch (e: GattException) {
            assertNull(e.status)
        }
        val w = async { runCatching { q.write(a, byteArrayOf(1), true) } }
        runCurrent()
        q.onEvent(GattEvent.CharacteristicWrite(a, GattClient.GATT_INSUFFICIENT_ENCRYPTION))
        assertEquals(GattClient.GATT_INSUFFICIENT_ENCRYPTION, (w.await().exceptionOrNull() as GattException).status)
    }

    @Test
    fun mtuFallsBackToNullWithoutAnswer() = runTest {
        val q = GattQueue(Recorder())
        assertNull(q.requestMtu(247))
        val m = async { q.requestMtu(247) }
        runCurrent()
        q.onEvent(GattEvent.MtuChanged(517, 0))
        assertEquals(517, m.await())
    }

    @Test
    fun linkLossFailsThePendingOperation() = runTest {
        val q = GattQueue(Recorder())
        val r = async { runCatching { q.read(a) } }
        runCurrent()
        q.failPending("link lost")
        assertTrue(r.await().exceptionOrNull() is GattException)
    }
}
