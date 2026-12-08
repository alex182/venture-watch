package com.venturewatch.transport

/** Link state of the active watch transport (T9). */
sealed interface WatchLinkState {
    data object Disconnected : WatchLinkState

    data object Scanning : WatchLinkState

    data object Connecting : WatchLinkState

    data class Connected(val name: String) : WatchLinkState
}
