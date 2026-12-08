package com.venturewatch.transport.ble

import com.venturewatch.protocol.WatchGatt
import com.venturewatch.transport.FrameLink
import com.venturewatch.transport.fake.SimulatedWatch
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** Knobs for one fake peripheral. */
class FakePeripheral(
    val watch: SimulatedWatch,
    var connectStatus: Int = 0,
    /** null: the MTU request is never answered. */
    var mtuAnswer: Int? = 247,
    var isWatch: Boolean = true,
    var requiresBonding: Boolean = false,
    /** Like Android: hold the CCCD write and start pairing; the user confirms after [userConfirmsAfterMs]. */
    var holdsUntilPaired: Boolean = false,
    var userConfirmsAfterMs: Long = 10_000,
    var bonded: Boolean = false,
    var info: String = """{"v":1,"fw":"0.1.0","bat":64}"""
) {
    val clients = mutableListOf<FakeGattClient>()
    val log = mutableListOf<String>()

    /** Drops the current link, like walking out of range. */
    fun dropLink() = clients.lastOrNull()?.drop()
}

/** A [GattClient] whose peripheral is a [SimulatedWatch] (the same code the Virtual Watch uses). */
class FakeGattClient(
    private val scope: CoroutineScope,
    private val p: FakePeripheral,
    private val onEvent: (GattEvent) -> Unit
) : GattClient {
    private var conn: CoroutineScope? = null
    private var toWatch: Channel<ByteArray>? = null
    private var notifying = false
    private var connected = false
    private var operationInFlight = false

    private fun later(e: GattEvent) {
        scope.launch {
            yield()
            operationInFlight = false
            onEvent(e)
        }
    }

    /** Like Android: a second operation while one is in flight is refused. */
    private fun startOp(name: String): Boolean {
        p.log += name
        if (operationInFlight && !p.holdsUntilPaired) error("GATT operation $name started while another is in flight")
        operationInFlight = true
        return true
    }

    override fun connect(): Boolean {
        p.log += "connect"
        if (p.connectStatus != 0) {
            later(GattEvent.ConnectionChanged(p.connectStatus, false))
            return true
        }
        connected = true
        val c = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        conn = c
        val inbox = Channel<ByteArray>(Channel.UNLIMITED)
        toWatch = inbox
        val link = object : FrameLink {
            override val mtu: Int get() = p.mtuAnswer ?: WatchGatt.DEFAULT_MTU
            override val frames: Flow<ByteArray> = inbox.receiveAsFlow()

            override suspend fun write(frame: ByteArray) {
                check(frame.size <= mtu - WatchGatt.ATT_OVERHEAD) { "notification larger than MTU" }
                if (notifying && connected) onEvent(GattEvent.Notification(WatchGatt.TX, frame))
            }
        }
        p.watch.attachForTest(link, c)
        later(GattEvent.ConnectionChanged(0, true))
        return true
    }

    override fun discoverServices() = startOp("discover").also { later(GattEvent.ServicesDiscovered(0)) }

    override fun hasCharacteristic(uuid: UUID) = p.isWatch

    override fun requestMtu(mtu: Int): Boolean {
        p.log += "mtu $mtu"
        p.mtuAnswer?.let { later(GattEvent.MtuChanged(minOf(it, mtu), 0)) }
        return true
    }

    override fun readCharacteristic(uuid: UUID): Boolean {
        startOp("read")
        val status = if (p.requiresBonding && !p.bonded) GattClient.GATT_INSUFFICIENT_AUTHENTICATION else 0
        later(GattEvent.CharacteristicRead(uuid, p.info.encodeToByteArray(), status))
        return true
    }

    override fun writeCharacteristic(uuid: UUID, value: ByteArray, withResponse: Boolean): Int {
        startOp("write")
        val mtu = p.mtuAnswer ?: WatchGatt.DEFAULT_MTU
        check(value.size <= mtu - WatchGatt.ATT_OVERHEAD) { "write larger than MTU" }
        toWatch?.trySend(value)
        later(GattEvent.CharacteristicWrite(uuid, 0))
        return 0
    }

    override fun enableNotifications(uuid: UUID): Int {
        startOp("cccd")
        if (p.holdsUntilPaired && !p.bonded) {
            p.log += "pairing request"
            onEvent(GattEvent.BondStateChanged(bonded = false, bonding = true))
            scope.launch {
                kotlinx.coroutines.delay(p.userConfirmsAfterMs)
                p.bonded = true
                onEvent(GattEvent.BondStateChanged(bonded = true, bonding = false))
                notifying = true
                operationInFlight = false
                onEvent(GattEvent.DescriptorWrite(uuid, GattClient.CCCD, 0))
            }
            return 0
        }
        val status = if (p.requiresBonding && !p.bonded) GattClient.GATT_INSUFFICIENT_ENCRYPTION else 0
        if (status == 0) notifying = true
        later(GattEvent.DescriptorWrite(uuid, GattClient.CCCD, status))
        return 0
    }

    override fun createBond(): Boolean {
        p.log += "bond"
        scope.launch {
            yield()
            p.bonded = true
            onEvent(GattEvent.BondStateChanged(bonded = true, bonding = false))
        }
        return true
    }

    override fun isBonded() = p.bonded

    fun drop() {
        if (!connected) return
        teardown()
        onEvent(GattEvent.ConnectionChanged(8, false))
    }

    private fun teardown() {
        connected = false
        p.watch.detachForTest()
        conn?.cancel()
        conn = null
    }

    override fun disconnect() {
        p.log += "disconnect"
        if (connected) teardown()
    }

    override fun close() {
        p.log += "close"
    }
}
