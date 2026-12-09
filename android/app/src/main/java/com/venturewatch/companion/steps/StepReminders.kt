package com.venturewatch.companion.steps

import com.venturewatch.protocol.Notify
import com.venturewatch.transport.SendResult
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * At the reminder hours from Settings, tells the watch today's steps and how many are left
 * to the goal, as a notification. Skipped when the watch isn't connected: an old count later
 * would be wrong.
 */
class StepReminders(
    private val scope: CoroutineScope,
    private val settings: StepsSettings,
    private val store: StepsStore,
    private val linkUp: Flow<Boolean>,
    private val send: suspend (Notify) -> SendResult,
    private val now: () -> ZonedDateTime = { ZonedDateTime.now(ZoneId.systemDefault()) },
    private val log: (String) -> Unit = {}
) {
    fun start() {
        scope.launch {
            combine(settings.remindersOn, settings.reminderHours) { on, hours -> if (on) hours else emptySet() }
                .collectLatest { hours ->
                    while (true) {
                        val next = StepsReport.nextReminder(now(), hours) ?: return@collectLatest
                        delay(Duration.between(now(), next).toMillis().coerceAtLeast(0))
                        remindNow()
                        delay(1_000) // past the hour, so the same one isn't picked again
                    }
                }
        }
    }

    /** Sends today's count now. Returns what happened, for the log and the debug hook. */
    suspend fun remindNow(): String {
        if (!linkUp.first()) return "steps reminder skipped: watch not connected".also(log)
        val goal = settings.goal.first()
        val today = store.total(now().toLocalDate())
        val (title, body) = StepsReport.reminder(today, goal)
        val result = send(Notify(0, title = title, body = body, tag = TAG, ts = now().toEpochSecond()))
        return "steps reminder: $title ($result)".also(log)
    }

    companion object {
        /** Each reminder replaces the last one on the watch. */
        const val TAG = "steps"
    }
}
