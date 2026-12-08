package com.venturewatch.companion.ha

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest

/**
 * Whether the Home Assistant connection should be up: while the app is on screen or the
 * bridge service runs. Leaving the screen counts only after [graceMs], so turning the
 * phone or switching apps for a moment doesn't drop the connection. Stopping the bridge
 * while the app is in the background takes effect at once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun connectionWanted(uiVisible: Flow<Boolean>, bridgeRunning: Flow<Boolean>, graceMs: Long = 5_000): Flow<Boolean> {
    val ui = uiVisible.distinctUntilChanged().transformLatest { visible ->
        if (!visible) delay(graceMs)
        emit(visible)
    }
    return combine(ui, bridgeRunning) { u, b -> u || b }.distinctUntilChanged()
}
