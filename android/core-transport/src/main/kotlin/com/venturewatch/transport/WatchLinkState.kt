package com.venturewatch.transport

/** What the phone knows about the connected watch: its `hello` plus the `INFO` characteristic. */
data class WatchInfo(
    val name: String,
    val protocolVersion: Int,
    val firmware: String? = null,
    /** 0-100, or null when unknown. */
    val battery: Int? = null,
    val caps: List<String> = emptyList()
)

/** Link state of the active watch transport. */
sealed interface WatchLinkState {
    data object Disconnected : WatchLinkState

    data object Scanning : WatchLinkState

    data object Connecting : WatchLinkState

    /** The hello handshake is done; messages can flow. */
    data class Connected(val info: WatchInfo) : WatchLinkState

    /** The last attempt failed; [reason] is shown to the user. */
    data class Failed(val reason: String) : WatchLinkState
}
