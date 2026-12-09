package com.venturewatch.companion.tv

import com.venturewatch.ha.EntityState
import com.venturewatch.ha.HaCommandException
import com.venturewatch.ha.HaConnectionState
import com.venturewatch.ha.HaNotConnectedException
import com.venturewatch.ha.HaWebSocketClient
import com.venturewatch.ha.ServiceTarget
import com.venturewatch.ha.asStateChanged
import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.MediaOp
import com.venturewatch.protocol.PlayerInfo
import com.venturewatch.protocol.Players
import java.time.OffsetDateTime
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * The media players in Home Assistant (`media_player.*`: an NVIDIA Shield through the Android TV
 * Remote or Cast integration, a Chromecast, a smart TV...) for the watch's TV app: their state
 * from `get_states` on each connect and `state_changed` after that, and the watch's buttons as
 * `media_player.*` services.
 */
class TvPlayers(
    private val scope: CoroutineScope,
    private val ha: HaWebSocketClient,
    /** The players the user picked, in order; null: [TvMapping.autoPick]. */
    chosen: Flow<List<String>?>,
    /** A picture Home Assistant serves at a path (`/api/media_player_proxy/...`), or null. */
    private val image: suspend (path: String) -> ByteArray?,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {}
) {
    private val _all = MutableStateFlow<Map<String, EntityState>>(emptyMap())

    /** Every media player in Home Assistant, by name: the Settings list. */
    val all: StateFlow<Map<String, EntityState>> = _all.asStateFlow()

    /**
     * The entities the watch shows, in order (the user's pick, or the automatic one). Entities
     * with the same name are one row ([groups]).
     */
    val shown: Flow<List<String>> = combine(_all, chosen) { all, ids -> ids ?: TvMapping.autoPick(all) }

    /** The rows of the watch's TV app: one per name, at most [Players.MAX_ITEMS]. */
    val groups: Flow<List<TvGroup>> = combine(_all, shown) { all, ids ->
        TvMapping.groups(all, ids).take(Players.MAX_ITEMS)
    }

    /** What the watch is sent; the positions are as of when the list was made. */
    val players: Flow<List<PlayerInfo>> = combine(_all, groups) { all, groups ->
        val now = clockMs()
        groups.map { TvMapping.info(it, all, now) }
    }

    fun start() {
        scope.launch {
            ha.subscribeEvents("state_changed").collect { event ->
                val change = event.asStateChanged() ?: return@collect
                if (!TvMapping.isPlayer(change.entityId)) return@collect
                val new = change.newState
                _all.update { if (new == null) it - change.entityId else it + (change.entityId to new) }
            }
        }
        scope.launch {
            ha.state.collectLatest { s ->
                if (s != HaConnectionState.Connected) return@collectLatest
                while (true) {
                    val states = runCatching { ha.getStates() }
                        .onFailure { log("TV: could not read Home Assistant (${it.message}); trying again soon") }
                        .getOrNull()
                    if (states != null) {
                        val players = states.filter { TvMapping.isPlayer(it.entityId) }.associateBy { it.entityId }
                        if (players.keys != _all.value.keys) log("TV: ${players.size} media players in Home Assistant")
                        _all.value = players
                        return@collectLatest // state_changed keeps it up to date from here
                    }
                    delay(RETRY_MS)
                }
            }
        }
    }

    /**
     * Runs a button of the watch on the row [eid] (a [TvGroup.id]), on the entity of the row
     * that can do it. Null when Home Assistant did it, otherwise the [Ack] error for the watch.
     */
    suspend fun command(eid: String, op: MediaOp, groupsNow: List<TvGroup>): String? {
        val group = groupsNow.firstOrNull { it.id == eid } ?: return Ack.ERR_UNKNOWN_ENTITY
        if (ha.state.value != HaConnectionState.Connected) return Ack.ERR_HA_OFFLINE
        val all = _all.value
        val target = TvMapping.memberFor(op, group, all) ?: return Ack.ERR_FAILED
        val (service, data) = TvMapping.service(op, group, all[target], all) ?: return Ack.ERR_BAD_FIELD
        return try {
            val done = withTimeoutOrNull(COMMAND_TIMEOUT_MS) {
                ha.callService("media_player", service, data ?: JsonObject(emptyMap()), ServiceTarget(target))
                true
            }
            if (done == null) {
                log("TV: $service on $target took too long")
                Ack.ERR_FAILED
            } else {
                log("TV: $service on $target")
                null
            }
        } catch (e: HaCommandException) {
            log("TV: $service on $target refused: ${e.message}")
            Ack.ERR_FAILED
        } catch (_: HaNotConnectedException) {
            Ack.ERR_HA_OFFLINE
        }
    }

    /** The picture of what the row [eid] plays, or null. */
    suspend fun artwork(eid: String, groupsNow: List<TvGroup>): ByteArray? {
        val group = groupsNow.firstOrNull { it.id == eid } ?: return null
        val all = _all.value
        val path = TvMapping.best(group, all)?.let(TvMapping::picturePath) ?: return null
        return image(path)
    }

    companion object {
        /** The watch asks again after 2 s and gives up after 8 s. */
        const val COMMAND_TIMEOUT_MS = 6_000L
        const val RETRY_MS = 15_000L
    }
}

/**
 * One row of the watch's TV app: the entities with one name, as one device (a Shield) is seen
 * through several integrations (Android TV Remote, Cast, Jellyfin, ...). [id], the first of
 * [members], is the row's `eid` on the watch.
 */
data class TvGroup(val members: List<String>) {
    val id: String get() = members.first()
}

/** Home Assistant media player state → what the watch shows, and buttons → services. */
object TvMapping {
    const val DOMAIN = "media_player"

    /** How far a position may be from where the watch thinks it is before it is sent again. */
    const val POSITION_SLACK_MS = 2_000L

    fun isPlayer(entityId: String) = entityId.substringBefore('.') == DOMAIN

    /**
     * Without a pick: the Shields. Players whose id or name says Shield, by name, as rows of one
     * name; of those, the rows Home Assistant calls a TV (`device_class` tv) that can be
     * controlled; if none, every row that is there at all.
     */
    fun autoPick(all: Map<String, EntityState>): List<String> {
        val ids = all.values
            .filter { isPlayer(it.entityId) && SHIELD in (it.entityId + " " + it.displayName).lowercase() }
            .sortedWith(compareBy({ it.displayName.lowercase() }, { it.entityId }))
            .map { it.entityId }
        val rows = groups(all, ids)
        fun members(g: TvGroup) = g.members.mapNotNull { all[it] }
        val tvs = rows.filter { g ->
            members(g).any { it.attributes.text("device_class") == "tv" } && members(g).any { features(it) != 0 }
        }
        val pick = tvs.ifEmpty { rows.filter { g -> members(g).any { it.state !in GONE_STATES } } }
        return pick.flatMap { it.members }
    }

    /** [ids] in rows: entities with the same name together, in the order the names come first. */
    fun groups(all: Map<String, EntityState>, ids: List<String>): List<TvGroup> {
        val byName = LinkedHashMap<String, MutableList<String>>()
        for (id in ids.distinct()) {
            val name = (all[id]?.displayName ?: id).trim().lowercase()
            byName.getOrPut(name) { mutableListOf() } += id
        }
        return byName.values.map { TvGroup(it) }
    }

    /** The member that says most about what the device does: playing over paused over idle over off. */
    fun best(group: TvGroup, all: Map<String, EntityState>): EntityState? =
        group.members.mapNotNull { all[it] }.maxByOrNull(::score)

    /** The row for the watch: the [best] member's state, under the row's id. */
    fun info(group: TvGroup, all: Map<String, EntityState>, nowMs: Long): PlayerInfo {
        val best = best(group, all) ?: return missing(group.id)
        var p = info(best, nowMs).copy(eid = group.id)
        if (p.vol == null) {
            // The one that plays may not know the volume (Jellyfin); the TV's own entity does.
            val withVol = group.members.mapNotNull { all[it] }
                .filter { it.state !in OFF_STATES && it.attributes["volume_level"] != null }
                .maxByOrNull(::score)
            if (withVol != null) {
                val v = info(withVol, nowMs)
                p = p.copy(vol = v.vol, muted = v.muted)
            }
        }
        return p
    }

    /**
     * The member to send [op] to: the most telling one that is there and says it can do it
     * (`supported_features`); the most telling one when none says so.
     */
    fun memberFor(op: MediaOp, group: TvGroup, all: Map<String, EntityState>): String? {
        val present = group.members.mapNotNull { all[it] }.filter { it.state !in GONE_STATES }
            .sortedByDescending(::score)
        if (present.isEmpty()) return null
        val turnOn = op == MediaOp.Power && best(group, all)?.state in OFF_STATES
        val need = when (op) {
            MediaOp.Toggle -> FEATURE_PAUSE or FEATURE_PLAY
            MediaOp.Next -> FEATURE_NEXT
            MediaOp.Prev -> FEATURE_PREVIOUS
            MediaOp.VolumeUp, MediaOp.VolumeDown -> FEATURE_VOLUME_STEP or FEATURE_VOLUME_SET
            MediaOp.Mute -> FEATURE_VOLUME_MUTE
            MediaOp.Power -> if (turnOn) FEATURE_TURN_ON else FEATURE_TURN_OFF
            MediaOp.Queue, MediaOp.PlayItem -> return null
        }
        val able = present.filter { features(it) and need != 0 }
        // Turning off: one that is on. Play/pause: one that plays something.
        val pick = when {
            op == MediaOp.Power && !turnOn -> able.firstOrNull { it.state !in OFF_STATES }
            else -> able.firstOrNull()
        }
        return (pick ?: present.first()).entityId
    }

    private fun features(e: EntityState): Int = (e.attributes["supported_features"] as? JsonPrimitive)
        ?.contentOrNull?.toDoubleOrNull()?.toInt() ?: 0

    private fun score(e: EntityState): Int {
        val base = when (e.state) {
            PlayerInfo.ST_PLAYING -> 50
            PlayerInfo.ST_PAUSED, PlayerInfo.ST_BUFFERING -> 40
            PlayerInfo.ST_IDLE, PlayerInfo.ST_ON -> 20
            PlayerInfo.ST_STANDBY, PlayerInfo.ST_OFF -> 10
            else -> 0
        }
        val title = if (e.attributes.text("media_title") != null) 5 else 0
        val picture = if (picturePath(e) != null) 2 else 0
        return base + title + picture
    }

    fun info(e: EntityState, nowMs: Long): PlayerInfo {
        val a = e.attributes
        val playing = e.state == PlayerInfo.ST_PLAYING
        val durMs = a.num("media_duration")?.let { (it * 1000).toLong() }?.takeIf { it > 0 }
        val posMs = a.num("media_position")?.let { pos ->
            val at = a.text("media_position_updated_at")?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() }
            val moved = if (playing && at != null) (nowMs - at.toInstant().toEpochMilli()).coerceAtLeast(0) else 0L
            val ms = (pos * 1000).toLong() + moved
            durMs?.let { ms.coerceIn(0, it) } ?: ms.coerceAtLeast(0)
        }
        val on = e.state !in OFF_STATES
        return PlayerInfo(
            eid = e.entityId,
            name = e.displayName,
            st = e.state,
            app = (a.text("app_name") ?: a.text("source"))?.takeIf { on },
            title = a.text("media_title")?.takeIf { on },
            sub = subtitle(a)?.takeIf { on },
            pos = posMs?.takeIf { on },
            dur = durMs?.takeIf { on },
            vol = a.num("volume_level")?.let { (it * 100).roundToInt().coerceIn(0, 100) },
            muted = (a["is_volume_muted"] as? JsonPrimitive)?.booleanOrNull ?: false,
            art = picturePath(e)?.takeIf { on }?.let { Integer.toHexString(it.hashCode()) }
        )
    }

    /** A chosen player Home Assistant doesn't have (now). */
    fun missing(id: String) = PlayerInfo(id, id.substringAfter('.'), PlayerInfo.ST_UNAVAILABLE)

    /** The artist, else "Series S1 E2", else the album. */
    fun subtitle(a: JsonObject): String? {
        a.text("media_artist")?.let { return it }
        val series = a.text("media_series_title")
        if (series != null) {
            val ep = listOfNotNull(a.text("media_season")?.let { "S$it" }, a.text("media_episode")?.let { "E$it" })
            return (listOf(series) + ep).joinToString(" ")
        }
        return a.text("media_album_name")
    }

    /**
     * Where Home Assistant serves the picture: `entity_picture_local` when the picture itself is
     * elsewhere, else `entity_picture`. Only paths on Home Assistant: the token never leaves it.
     */
    fun picturePath(e: EntityState): String? = (
        e.attributes.text("entity_picture_local")
            ?: e.attributes.text("entity_picture")
        )
        ?.takeIf { it.startsWith("/") }

    /** The service for [op] on the row [group], sent to its member [e]. Power follows the row's state. */
    fun service(
        op: MediaOp,
        group: TvGroup,
        e: EntityState?,
        all: Map<String, EntityState> = emptyMap()
    ): Pair<String, JsonObject?>? = if (op == MediaOp.Power) {
        val off = (best(group, all) ?: e)?.state?.let { it in OFF_STATES } ?: true
        (if (off) "turn_on" else "turn_off") to null
    } else {
        service(op, e)
    }

    /** The `media_player` service and its data for a button; null for one players don't have. */
    fun service(op: MediaOp, e: EntityState?): Pair<String, JsonObject?>? = when (op) {
        MediaOp.Toggle -> "media_play_pause" to null

        MediaOp.Next -> "media_next_track" to null

        MediaOp.Prev -> "media_previous_track" to null

        MediaOp.VolumeUp -> "volume_up" to null

        MediaOp.VolumeDown -> "volume_down" to null

        MediaOp.Mute -> {
            val muted = (e?.attributes?.get("is_volume_muted") as? JsonPrimitive)?.booleanOrNull ?: false
            "volume_mute" to buildJsonObject { put("is_volume_muted", !muted) }
        }

        MediaOp.Power -> (if (e == null || e.state in OFF_STATES) "turn_on" else "turn_off") to null

        MediaOp.Queue, MediaOp.PlayItem -> null
    }

    /**
     * Whether the watch, sent [old] at [oldAtMs], would show the same as [new] at [nowMs]: the
     * same but for positions that moved on as the watch moves them (within [POSITION_SLACK_MS]).
     */
    fun sameShown(old: List<PlayerInfo>?, oldAtMs: Long, new: List<PlayerInfo>, nowMs: Long): Boolean {
        if (old == null || old.size != new.size) return false
        return old.zip(new).all { (o, n) ->
            if (o.copy(pos = null) != n.copy(pos = null)) return@all false
            val op = o.pos
            val np = n.pos
            if (op == null || np == null) return@all op == np
            val moved = if (o.st == PlayerInfo.ST_PLAYING) nowMs - oldAtMs else 0L
            val expected = o.dur?.let { (op + moved).coerceAtMost(it) } ?: (op + moved)
            abs(expected - np) <= POSITION_SLACK_MS
        }
    }

    private const val SHIELD = "shield"
    private val OFF_STATES = setOf(PlayerInfo.ST_OFF, PlayerInfo.ST_STANDBY, PlayerInfo.ST_UNAVAILABLE, "unknown")
    private val GONE_STATES = setOf(PlayerInfo.ST_UNAVAILABLE, "unknown")
    private const val FEATURE_PAUSE = 1
    private const val FEATURE_VOLUME_SET = 4
    private const val FEATURE_VOLUME_MUTE = 8
    private const val FEATURE_PREVIOUS = 16
    private const val FEATURE_NEXT = 32
    private const val FEATURE_TURN_ON = 128
    private const val FEATURE_TURN_OFF = 256
    private const val FEATURE_VOLUME_STEP = 1024
    private const val FEATURE_PLAY = 16384

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
}
