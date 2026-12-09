package com.venturewatch.companion.findphone

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Makes the noise. [start] may throw; [stop] puts everything back as it was. */
interface Ringer {
    fun start()
    fun stop()
}

/** Shows or removes the "Finding your phone" notification with its Stop button. */
interface FindPhoneNotice {
    fun show()
    fun hide()
}

/**
 * Find my phone: the watch (or the app) starts it, and it rings at full alarm volume until it is
 * stopped on the watch, in the app or from the notification, or [timeoutMs] passes.
 * [ringing] is what the watch is told (docs/protocol.md "find").
 */
class PhoneFinder(
    private val scope: CoroutineScope,
    private val ringer: Ringer,
    private val notice: FindPhoneNotice,
    private val timeoutMs: Long = TIMEOUT_MS,
    private val log: (String) -> Unit = {}
) {
    private val _ringing = MutableStateFlow(false)
    val ringing: StateFlow<Boolean> = _ringing.asStateFlow()

    private var timeout: Job? = null

    /** Returns false if the phone can't ring (the sound could not start). */
    @Synchronized
    fun start(from: String): Boolean {
        if (_ringing.value) return true
        try {
            ringer.start()
        } catch (e: Exception) {
            log("find phone: could not ring (${e.javaClass.simpleName})")
            runCatching { ringer.stop() }
            return false
        }
        notice.show()
        _ringing.value = true
        log("find phone: ringing (from the $from)")
        timeout = scope.launch {
            delay(timeoutMs)
            stop("timeout")
        }
        return true
    }

    @Synchronized
    fun stop(from: String) {
        if (!_ringing.value) return
        timeout?.cancel()
        timeout = null
        runCatching { ringer.stop() }
        notice.hide()
        _ringing.value = false
        log(
            "find phone: stopped (${if (from == "timeout") "after ${timeoutMs / 60_000} minutes" else "from the $from"})"
        )
    }

    companion object {
        const val TIMEOUT_MS = 5 * 60 * 1000L
    }
}
