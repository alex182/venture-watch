package com.venturewatch.companion.steps

import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Steps by day and hour from the watch, kept in one small JSON file ([KEEP_DAYS] days). */
class StepsStore(private val file: File, private val log: (String) -> Unit = {}) {
    private val lock = Mutex()
    private val _days = MutableStateFlow(load())
    val days: StateFlow<Map<LocalDate, StepHours>> = _days.asStateFlow()

    /** Merges a day from the watch ([StepsReport.merge]) and saves. */
    suspend fun put(date: LocalDate, hours: StepHours) = lock.withLock {
        val merged = StepsReport.merge(_days.value[date], hours)
        if (merged == _days.value[date]) return@withLock
        val next = (_days.value + (date to merged)).entries
            .sortedByDescending { it.key }
            .take(KEEP_DAYS)
            .associate { it.key to it.value }
        _days.value = next
        withContext(Dispatchers.IO) { save(next) }
    }

    fun total(date: LocalDate): Int = _days.value[date]?.sum() ?: 0

    private fun load(): Map<LocalDate, StepHours> = try {
        if (!file.exists()) {
            emptyMap()
        } else {
            json.decodeFromString<List<Stored>>(file.readText())
                .filter { it.hours.size == 24 }
                .associate { LocalDate.parse(it.date) to it.hours }
        }
    } catch (e: Exception) {
        log("steps: could not read ${file.name} (${e.message}); starting empty")
        emptyMap()
    }

    private fun save(days: Map<LocalDate, StepHours>) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(days.map { (d, h) -> Stored(d.toString(), h) }))
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    @Serializable
    private data class Stored(val date: String, val hours: List<Int>)

    companion object {
        const val KEEP_DAYS = 400
        private val json = Json { ignoreUnknownKeys = true }
    }
}
