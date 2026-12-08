package com.venturewatch.ha

/** Connection state of the Home Assistant client (T6). */
sealed interface HaConnectionState {
    data object Disconnected : HaConnectionState

    data object Connecting : HaConnectionState

    data object Authenticating : HaConnectionState

    data object Connected : HaConnectionState

    data class AuthFailed(val reason: String) : HaConnectionState
}
