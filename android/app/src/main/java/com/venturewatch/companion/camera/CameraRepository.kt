package com.venturewatch.companion.camera

import com.venturewatch.ha.EntityState
import com.venturewatch.ha.HaConnectionState
import com.venturewatch.ha.HaWebSocketClient
import com.venturewatch.protocol.CameraInfo
import com.venturewatch.protocol.Limits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Every `camera.*` entity in Home Assistant, for the watch's Cameras app: fetched on connect and
 * every [REFRESH_MS] after that (cameras are rarely added, and their state changes all the time).
 */
class CameraRepository(
    private val scope: CoroutineScope,
    private val ha: HaWebSocketClient,
    private val log: (String) -> Unit = {}
) {
    private val _cameras = MutableStateFlow<List<CameraInfo>>(emptyList())
    val cameras: StateFlow<List<CameraInfo>> = _cameras.asStateFlow()

    fun start() {
        scope.launch {
            ha.state.collectLatest { s ->
                if (s != HaConnectionState.Connected) return@collectLatest
                while (true) {
                    val all = runCatching { ha.getStates() }
                        .onFailure { log("cameras: could not read Home Assistant (${it.message}); trying again soon") }
                        .getOrNull()
                    if (all != null) {
                        val list = fromStates(all)
                        if (list != _cameras.value) log("cameras: ${list.size} in Home Assistant")
                        _cameras.value = list
                    }
                    // A failed read is tried again soon, not in 5 minutes: until then the watch has no cameras.
                    delay(if (all != null) REFRESH_MS else RETRY_MS)
                }
            }
        }
    }

    companion object {
        const val DOMAIN = "camera"
        const val REFRESH_MS = 5 * 60 * 1000L
        const val RETRY_MS = 15_000L

        /** Sorted by name; at most [Limits.MAX_CAMERAS]. */
        fun fromStates(all: List<EntityState>): List<CameraInfo> = all.filter { it.domain == DOMAIN }
            .sortedBy { it.displayName.lowercase() }
            .take(Limits.MAX_CAMERAS)
            .map { CameraInfo(it.entityId, it.displayName) }
    }
}
