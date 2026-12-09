package com.venturewatch.companion.tv

import com.venturewatch.ha.EntityState
import com.venturewatch.protocol.MediaOp
import com.venturewatch.protocol.PlayerInfo
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvMappingTest {
    private fun state(id: String, st: String, attrs: String = "{}"): EntityState = EntityState.fromJson(
        Json.parseToJsonElement("""{"entity_id":"$id","state":"$st","attributes":$attrs}""").jsonObject
    )!!

    private val now = Instant.parse("2026-12-09T20:00:10Z").toEpochMilli()

    private val show = state(
        "media_player.living_room_shield",
        "playing",
        """{"friendly_name":"Living room SHIELD","app_name":"Netflix","media_title":"Chapter 1",
            "media_series_title":"House of Cards","media_season":"1","media_episode":1,
            "media_duration":3600,"media_position":45.5,"media_position_updated_at":"2026-12-09T20:00:00+00:00",
            "volume_level":0.333,"is_volume_muted":false,
            "entity_picture":"/api/media_player_proxy/media_player.living_room_shield?token=x&cache=1"}"""
    )

    @Test
    fun aPlayingShow() {
        val p = TvMapping.info(show, now)
        assertEquals("Living room SHIELD", p.name)
        assertEquals(PlayerInfo.ST_PLAYING, p.st)
        assertEquals("Netflix", p.app)
        assertEquals("Chapter 1", p.title)
        assertEquals("House of Cards S1 E1", p.sub)
        assertEquals(55_500L, p.pos) // 45.5 s, 10 s ago
        assertEquals(3_600_000L, p.dur)
        assertEquals(33, p.vol)
        assertFalse(p.muted)
        assertEquals(Integer.toHexString(show.attributes["entity_picture"].toString().trim('"').hashCode()), p.art)
    }

    @Test
    fun pausedPositionsStayAndNeverPassTheEnd() {
        val paused = state(
            "media_player.a",
            "paused",
            """{"media_duration":100,"media_position":99,"media_position_updated_at":"2026-12-09T19:00:00Z"}"""
        )
        assertEquals(99_000L, TvMapping.info(paused, now).pos)
        val playing = state(
            "media_player.a",
            "playing",
            """{"media_duration":100,"media_position":99,"media_position_updated_at":"2026-12-09T19:00:00Z"}"""
        )
        assertEquals(100_000L, TvMapping.info(playing, now).pos)
    }

    @Test
    fun anOffPlayerShowsNothingButItsVolume() {
        val off = state(
            "media_player.bedroom_shield",
            "off",
            """{"friendly_name":"Bedroom SHIELD","app_name":"YouTube","media_title":"Old","volume_level":0.5}"""
        )
        val p = TvMapping.info(off, now)
        assertEquals(PlayerInfo.ST_OFF, p.st)
        assertNull(p.app)
        assertNull(p.title)
        assertNull(p.art)
        assertEquals(50, p.vol)
        // No volume attribute: unknown, not 0.
        assertNull(TvMapping.info(state("media_player.x", "idle"), now).vol)
    }

    @Test
    fun subtitleIsTheArtistOrTheSeriesOrTheAlbum() {
        fun sub(attrs: String) = TvMapping.subtitle(Json.parseToJsonElement(attrs).jsonObject)
        assertEquals("Artist", sub("""{"media_artist":"Artist","media_album_name":"Album"}"""))
        assertEquals("Show", sub("""{"media_series_title":"Show"}"""))
        assertEquals("Album", sub("""{"media_album_name":"Album"}"""))
        assertNull(sub("{}"))
    }

    @Test
    fun picturesOnlyFromHomeAssistant() {
        val remote = state(
            "media_player.a",
            "playing",
            """{"entity_picture":"https://example.com/a.jpg","entity_picture_local":"/api/media_player_proxy/media_player.a"}"""
        )
        assertEquals("/api/media_player_proxy/media_player.a", TvMapping.picturePath(remote))
        assertNull(
            TvMapping.picturePath(
                state("media_player.a", "playing", """{"entity_picture":"https://example.com/a.jpg"}""")
            )
        )
    }

    @Test
    fun automaticPickIsThePlayersNamedShield() {
        val all = listOf(
            state("media_player.bedroom", "off", """{"friendly_name":"Bedroom SHIELD"}"""),
            state("media_player.shield_tv", "off", """{"friendly_name":"Living room"}"""),
            state("media_player.gone", "unavailable", """{"friendly_name":"Old Shield"}"""),
            state("media_player.kitchen", "off", """{"friendly_name":"Kitchen speaker"}""")
        ).associateBy { it.entityId }
        // None says it is a TV: every Shield row that is there at all.
        assertEquals(listOf("media_player.bedroom", "media_player.shield_tv"), TvMapping.autoPick(all))
    }

    /** A home like the one this was made for: two Shields, each seen through several integrations. */
    private val home = listOf(
        state(
            "media_player.office_shield",
            "on",
            """{"friendly_name":"Office Shield","device_class":"tv",
            "app_name":"Wholphin","supported_features":153529,"volume_level":0.4,"is_volume_muted":false}"""
        ),
        state(
            "media_player.office_shield_6",
            "playing",
            """{"friendly_name":"Office Shield","media_title":"Suspicions",
            "supported_features":6443523,"entity_picture":"/api/media_player_proxy/media_player.office_shield_6?c=1"}"""
        ),
        state(
            "media_player.office_shield_3",
            "idle",
            """{"friendly_name":"Office Shield","app_name":"Jellyfin","supported_features":152461}"""
        ),
        state(
            "media_player.office_shield_2",
            "unavailable",
            """{"friendly_name":"Office Shield","supported_features":6443535}"""
        ),
        state(
            "media_player.shield_3",
            "off",
            """{"friendly_name":"Livingroom Shield","device_class":"tv","supported_features":153529}"""
        ),
        state("media_player.shield_4", "off", """{"friendly_name":"Livingroom Shield","supported_features":152511}"""),
        state("media_player.shield", "unavailable", """{"friendly_name":"SHIELD","supported_features":131840}"""),
        state(
            "media_player.combined",
            "off",
            """{"friendly_name":"Office Shield Combined","device_class":"tv","supported_features":0}"""
        ),
        state(
            "media_player.airplay",
            "idle",
            """{"friendly_name":"SHIELDAndroidTV-209[AirPlay]","supported_features":137093}"""
        )
    ).associateBy { it.entityId }

    @Test
    fun theShieldsAreOneRowEach() {
        val rows = TvMapping.groups(home, TvMapping.autoPick(home))
        assertEquals(listOf("Livingroom Shield", "Office Shield"), rows.map { home[it.id]!!.displayName })
        assertEquals(4, rows[1].members.size)
        // The row shows the one that plays, its volume from the TV's own entity.
        val office = TvMapping.info(rows[1], home, now)
        assertEquals(rows[1].id, office.eid)
        assertEquals(PlayerInfo.ST_PLAYING, office.st)
        assertEquals("Suspicions", office.title)
        assertEquals(40, office.vol)
        assertEquals(PlayerInfo.ST_OFF, TvMapping.info(rows[0], home, now).st)
    }

    @Test
    fun eachButtonGoesToAnEntityThatCanDoIt() {
        val office = TvMapping.groups(home, TvMapping.autoPick(home))[1]
        // Play/pause: the one that plays. Skip, volume, mute and power: the TV's own entity.
        assertEquals("media_player.office_shield_6", TvMapping.memberFor(MediaOp.Toggle, office, home))
        assertEquals("media_player.office_shield", TvMapping.memberFor(MediaOp.Next, office, home))
        assertEquals("media_player.office_shield", TvMapping.memberFor(MediaOp.VolumeUp, office, home))
        assertEquals("media_player.office_shield", TvMapping.memberFor(MediaOp.Mute, office, home))
        assertEquals("media_player.office_shield", TvMapping.memberFor(MediaOp.Power, office, home))
        assertEquals(
            "turn_off",
            TvMapping.service(MediaOp.Power, office, home["media_player.office_shield"], home)!!.first
        )
        val living = TvMapping.groups(home, TvMapping.autoPick(home))[0]
        assertEquals("turn_on", TvMapping.service(MediaOp.Power, living, home["media_player.shield_3"], home)!!.first)
        assertEquals("media_player.shield_3", TvMapping.memberFor(MediaOp.Power, living, home))
        // Nothing there: no one to send it to.
        val gone = TvMapping.groups(home, listOf("media_player.shield")).single()
        assertNull(TvMapping.memberFor(MediaOp.Toggle, gone, home))
    }

    @Test
    fun buttonsAreMediaPlayerServices() {
        assertEquals("media_play_pause" to null, TvMapping.service(MediaOp.Toggle, show))
        assertEquals("media_next_track" to null, TvMapping.service(MediaOp.Next, show))
        assertEquals("volume_down" to null, TvMapping.service(MediaOp.VolumeDown, show))
        val (mute, data) = TvMapping.service(MediaOp.Mute, show)!!
        assertEquals("volume_mute", mute)
        assertEquals("true", (data as JsonObject)["is_volume_muted"].toString())
        assertEquals("turn_off", TvMapping.service(MediaOp.Power, show)!!.first)
        assertEquals("turn_on", TvMapping.service(MediaOp.Power, state("media_player.a", "standby"))!!.first)
        assertNull(TvMapping.service(MediaOp.Queue, show))
    }

    @Test
    fun onlyRealChangesAreSentAgain() {
        val a = PlayerInfo("media_player.a", "A", PlayerInfo.ST_PLAYING, pos = 10_000, dur = 60_000)
        // 5 s later at 15 s: what the watch shows by itself.
        assertTrue(TvMapping.sameShown(listOf(a), 0, listOf(a.copy(pos = 15_500)), 5_000))
        // A seek.
        assertFalse(TvMapping.sameShown(listOf(a), 0, listOf(a.copy(pos = 40_000)), 5_000))
        // Paused: the position must not move.
        val p = a.copy(st = PlayerInfo.ST_PAUSED)
        assertFalse(TvMapping.sameShown(listOf(p), 0, listOf(p.copy(pos = 15_000)), 5_000))
        // Anything else.
        assertFalse(TvMapping.sameShown(listOf(a), 0, listOf(a.copy(vol = 10)), 0))
        assertFalse(TvMapping.sameShown(null, 0, listOf(a), 0))
        assertFalse(TvMapping.sameShown(listOf(a), 0, emptyList(), 0))
    }
}
