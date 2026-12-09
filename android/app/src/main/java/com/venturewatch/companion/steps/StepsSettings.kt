package com.venturewatch.companion.steps

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Settings → Steps: the daily goal and when the watch says how many steps are left. */
class StepsSettings(private val store: DataStore<Preferences>) {
    val goal: Flow<Int> = store.data.map { it[GOAL] ?: StepsReport.DEFAULT_GOAL }

    val remindersOn: Flow<Boolean> = store.data.map { it[REMINDERS_ON] ?: true }

    val reminderHours: Flow<Set<Int>> = store.data.map { p ->
        p[REMINDER_HOURS]?.split(',')?.mapNotNull { it.toIntOrNull() }?.toSet() ?: StepsReport.DEFAULT_REMINDER_HOURS
    }

    suspend fun setGoal(goal: Int) {
        store.edit { it[GOAL] = goal.coerceIn(StepsReport.GOAL_RANGE) }
    }

    suspend fun setRemindersOn(on: Boolean) {
        store.edit { it[REMINDERS_ON] = on }
    }

    suspend fun toggleReminderHour(hour: Int) {
        store.edit { p ->
            val now = p[REMINDER_HOURS]?.split(',')?.mapNotNull { it.toIntOrNull() }?.toSet()
                ?: StepsReport.DEFAULT_REMINDER_HOURS
            p[REMINDER_HOURS] = (if (hour in now) now - hour else now + hour).sorted().joinToString(",")
        }
    }

    private companion object {
        val GOAL = intPreferencesKey("steps_goal")
        val REMINDERS_ON = booleanPreferencesKey("steps_reminders_on")
        val REMINDER_HOURS = stringPreferencesKey("steps_reminder_hours")
    }
}
