package com.venturewatch.protocol

import java.util.UUID

/** GATT layout of the watch (docs/protocol.md §2). One service, three characteristics. */
object WatchGatt {
    val SERVICE: UUID = UUID.fromString("a21117bd-efce-4b9b-a732-12914049b42f")

    /** Phone → watch frames. Write and Write Without Response. */
    val RX: UUID = UUID.fromString("a21117be-efce-4b9b-a732-12914049b42f")

    /** Watch → phone frames. Notify. */
    val TX: UUID = UUID.fromString("a21117bf-efce-4b9b-a732-12914049b42f")

    /** Read: `{"v":1,"fw":"0.1.0","bat":87}`, at most [INFO_MAX_BYTES]. */
    val INFO: UUID = UUID.fromString("a21117c0-efce-4b9b-a732-12914049b42f")

    const val INFO_MAX_BYTES = 64

    /** MTU the phone asks for; Android 14+ asks for 517 whatever we pass, the watch caps it. */
    const val REQUESTED_MTU = 247
    const val DEFAULT_MTU = 23

    /** ATT header (opcode + handle) taken from every write/notification. */
    const val ATT_OVERHEAD = 3
}
