package com.venturewatch.companion.watch

import com.venturewatch.companion.data.SavedWatch
import com.venturewatch.companion.data.TransportKind
import com.venturewatch.companion.data.WatchSettingsRepository
import com.venturewatch.companion.diag.LogCategory
import com.venturewatch.companion.diag.Summaries
import com.venturewatch.protocol.WatchMessage
import com.venturewatch.transport.SendResult
import com.venturewatch.transport.WatchLinkState
import com.venturewatch.transport.WatchTarget
import com.venturewatch.transport.WatchTransport
import com.venturewatch.transport.fake.FakeWatchTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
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
    defaultKind: TransportKind,
    /** Each message sent to the watch, with its result (T14 log). */
    private val log: (LogCategory, String) -> Unit = { _, _ -> }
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

    /** The Bluetooth watch to reconnect to, or null. */
    val savedWatch: StateFlow<SavedWatch?> = settings.savedWatch.stateIn(scope, SharingStarted.Eagerly, null)

    /** Connects to the virtual watch, or to the saved Bluetooth watch (nothing if none is saved). */
    fun connect() {
        scope.launch {
            when (kind.value) {
                TransportKind.Virtual -> virtual.connect(WatchTarget.Virtual)

                TransportKind.Bluetooth -> {
                    val saved = settings.savedWatch.first() ?: return@launch
                    bluetooth.connect(WatchTarget.Ble(saved.address, saved.name))
                }
            }
        }
    }

    /** Remembers [watch] and connects to it. */
    fun connectTo(watch: SavedWatch) {
        scope.launch {
            settings.saveWatch(watch)
            bluetooth.connect(WatchTarget.Ble(watch.address, watch.name))
        }
    }

    /** Disconnects and forgets the saved Bluetooth watch. */
    fun forget() {
        scope.launch {
            bluetooth.disconnect()
            settings.forgetWatch()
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

    suspend fun send(msg: WatchMessage): SendResult = active.value.send(msg).also { r ->
        val category = if (r == SendResult.TimedOut) LogCategory.Error else LogCategory.Watch
        log(category, "to watch: ${Summaries.message(msg)}: ${Summaries.result(r)}")
    }

    suspend fun respond(to: WatchMessage, ok: Boolean, err: String? = null) = active.value.respond(to, ok, err)
}
