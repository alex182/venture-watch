package com.venturewatch.companion.ui.lights

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.venturewatch.companion.data.FavoritesRepository
import com.venturewatch.companion.data.HaSettings
import com.venturewatch.companion.ha.LightsRepository
import com.venturewatch.ha.EntityState
import com.venturewatch.ha.HaConnectionState
import com.venturewatch.ha.HaNotConnectedException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class LightUi(
    val entityId: String,
    val name: String,
    /** False when a favorite no longer exists in Home Assistant. */
    val known: Boolean,
    val available: Boolean,
    val isOn: Boolean,
    val dimmable: Boolean,
    /** 0-100 while on; null when off or not dimmable. */
    val percent: Int?,
    /** A door lock: [isOn] means locked and [lockState] is HA's state (locked, jammed, ...). */
    val isLock: Boolean = false,
    val lockState: String? = null,
    val isSwitch: Boolean = false,
    /** The name the user set for the watch; null means the watch shows [name]. */
    val watchName: String? = null
)

/**
 * Search: every word of [query] must appear in the name or the entity id (case ignored), so
 * "front lock" finds lock.front_door and "kit" finds Kitchen. A blank query matches nothing.
 */
fun LightUi.matches(query: String): Boolean {
    val words = query.lowercase().split(' ', '_', '.').filter { it.isNotBlank() }
    if (words.isEmpty()) return false
    val haystack = "${name.lowercase()} ${entityId.lowercase().replace('_', ' ')}"
    return words.all { it in haystack }
}

sealed interface LightsMessage {
    data class CommandFailed(val lightName: String) : LightsMessage

    data object Offline : LightsMessage

    data object WatchFull : LightsMessage
}

data class LightsUiState(
    val configured: Boolean = false,
    val connection: HaConnectionState = HaConnectionState.Disconnected,
    val favorites: List<LightUi> = emptyList(),
    val others: List<LightUi> = emptyList(),
    val message: LightsMessage? = null
) {
    val watchFull: Boolean get() = favorites.size >= FavoritesRepository.MAX_FAVORITES
}

class LightsViewModel(
    private val lights: LightsRepository,
    private val favorites: FavoritesRepository,
    connection: StateFlow<HaConnectionState>,
    settings: Flow<HaSettings>
) : ViewModel() {
    private val message = MutableStateFlow<LightsMessage?>(null)

    val state: StateFlow<LightsUiState> = combine(
        lights.lights,
        combine(favorites.favorites, favorites.watchNames) { ids, names -> ids to names },
        connection,
        settings,
        message
    ) { all, (favIds, names), conn, s, msg ->
        val favs = favIds.map { id ->
            (
                all[id]?.let(::toUi) ?: LightUi(
                    id,
                    id,
                    false,
                    false,
                    false,
                    false,
                    null,
                    isLock = id.startsWith("lock."),
                    isSwitch = id.startsWith("switch.")
                )
                ).copy(watchName = names[id])
        }
        val others = all.values.filter { it.entityId !in favIds }.sortedBy { it.displayName.lowercase() }.map(::toUi)
        LightsUiState(
            configured = s.baseUrl.isNotEmpty() && s.hasToken,
            connection = conn,
            favorites = favs,
            others = others,
            message = msg
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LightsUiState())

    private fun toUi(e: EntityState) = LightUi(
        entityId = e.entityId,
        name = e.displayName,
        known = true,
        available = e.isAvailable,
        isOn = if (e.isLock) e.isLocked else e.isOn,
        dimmable = !e.isLock && e.isDimmable,
        percent = if (!e.isLock && e.isOn) LightsRepository.percentOf(e) else null,
        isLock = e.isLock,
        lockState = if (e.isLock) e.state else null,
        isSwitch = e.domain == "switch"
    )

    private fun nameOf(id: String) = lights.lights.value[id]?.displayName ?: id

    private fun run(id: String, action: suspend () -> Unit) {
        viewModelScope.launch {
            message.value = null
            try {
                action()
            } catch (_: HaNotConnectedException) {
                message.value = LightsMessage.Offline
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                message.value = LightsMessage.CommandFailed(nameOf(id))
            }
        }
    }

    /** Lights toggle; a locked lock unlocks and any other lock state locks. */
    fun toggle(id: String) = run(id) {
        val e = lights.lights.value[id]
        when {
            e?.isLock != true -> lights.toggle(id)
            e.isLocked -> lights.unlock(id)
            else -> lights.lock(id)
        }
    }

    fun setPercent(id: String, percent: Int) = run(id) { lights.setBrightnessPercent(id, percent) }

    /** −/+ buttons: move to the next 10% step (10 is the lowest; use the switch to turn off). */
    fun step(id: String, up: Boolean) {
        val current = lights.lights.value[id]?.let { if (it.isOn) LightsRepository.percentOf(it) else 0 } ?: 0
        setPercent(id, nextStep(current, up))
    }

    fun setFavorite(id: String, favorite: Boolean) {
        viewModelScope.launch {
            message.value = null
            if (favorite) {
                if (!favorites.add(id)) message.value = LightsMessage.WatchFull
            } else {
                favorites.remove(id)
            }
        }
    }

    /** The name shown on the watch; blank goes back to Home Assistant's name. */
    fun rename(id: String, name: String?) {
        viewModelScope.launch { favorites.setWatchName(id, name) }
    }

    fun move(id: String, delta: Int) {
        viewModelScope.launch { favorites.move(id, delta) }
    }

    fun reorder(order: List<String>) {
        viewModelScope.launch { favorites.reorder(order) }
    }

    fun dismissMessage() {
        message.value = null
    }

    companion object {
        const val STEP = 10

        /** Next multiple of [STEP] above/below [current] (0 = off), kept within [STEP]..100. */
        fun nextStep(current: Int, up: Boolean): Int {
            val next = if (up) (current / STEP + 1) * STEP else (current - 1).floorDiv(STEP) * STEP
            return next.coerceIn(STEP, 100)
        }
    }
}
