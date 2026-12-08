package com.venturewatch.companion.watch

import com.venturewatch.companion.data.TransportKind
import com.venturewatch.companion.data.WatchSettingsRepository
import com.venturewatch.protocol.WatchMessage
import com.venturewatch.transport.SendResult
import com.venturewatch.transport.WatchLinkState
import com.venturewatch.transport.WatchTarget
import com.venturewatch.transport.WatchTransport
import com.venturewatch.transport.fake.FakeWatchTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The active watch transport, chosen by [WatchSettingsRepository]. The rest of the app
 * talks to this, so it works the same with the virtual watch and a real one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WatchManager(
    private val scope: CoroutineScope,
    private val settings: WatchSettingsRepository,
    val virtual: FakeWatchTransport,
    private val bluetooth: WatchTransport,
    defaultKind: TransportKind
) {
    val kind: StateFlow<TransportKind> = settings.transport.stateIn(scope, SharingStarted.Eagerly, defaultKind)

    private val active: StateFlow<WatchTransport> =
        kind.map { transportFor(it) }.stateIn(scope, SharingStarted.Eagerly, transportFor(defaultKind))

    val state: StateFlow<WatchLinkState> =
        active.flatMapLatest { it.state }.stateIn(scope, SharingStarted.Eagerly, WatchLinkState.Disconnected)

    /** Messages from the watch needing an answer. One collector: the watch sync. */
    val incoming: Flow<WatchMessage> = active.flatMapLatest { it.incoming }

    private fun transportFor(kind: TransportKind) = when (kind) {
        TransportKind.Virtual -> virtual
        TransportKind.Bluetooth -> bluetooth
    }

    /** Last BLE target; T10 stores and restores it. */
    private val bleTarget = MutableStateFlow<WatchTarget.Ble?>(null)

    fun connect() {
        scope.launch {
            val target: WatchTarget = when (kind.value) {
                TransportKind.Virtual -> WatchTarget.Virtual
                TransportKind.Bluetooth -> bleTarget.value ?: WatchTarget.Ble("")
            }
            active.value.connect(target)
        }
    }

    fun disconnect() {
        scope.launch { active.value.disconnect() }
    }

    fun select(kind: TransportKind) {
        scope.launch {
            active.value.disconnect()
            settings.setTransport(kind)
        }
    }

    suspend fun send(msg: WatchMessage): SendResult = active.value.send(msg)

    suspend fun respond(to: WatchMessage, ok: Boolean, err: String? = null) = active.value.respond(to, ok, err)
}

/** Stand-in until the BLE transport lands in T10. */
class BluetoothNotAvailableTransport : WatchTransport {
    private val _state = MutableStateFlow<WatchLinkState>(WatchLinkState.Disconnected)
    override val state: StateFlow<WatchLinkState> = _state
    override val incoming: Flow<WatchMessage> = kotlinx.coroutines.flow.emptyFlow()

    override suspend fun send(msg: WatchMessage) = SendResult.NotConnected

    override suspend fun respond(to: WatchMessage, ok: Boolean, err: String?) = Unit

    override suspend fun connect(target: WatchTarget) {
        _state.value = WatchLinkState.Failed(REASON)
    }

    override suspend fun disconnect() {
        _state.value = WatchLinkState.Disconnected
    }

    companion object {
        const val REASON = "Bluetooth watches are not supported in this version yet."
    }
}
