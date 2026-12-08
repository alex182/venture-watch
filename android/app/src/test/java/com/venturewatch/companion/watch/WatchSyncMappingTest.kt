package com.venturewatch.companion.watch

import com.venturewatch.ha.EntityState
import com.venturewatch.protocol.EntityInfo
import com.venturewatch.protocol.StateUpdate
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchSyncMappingTest {
    private fun e(id: String, state: String, brightness: Int? = null, modes: List<String> = emptyList()) =
        EntityState(id, state, "Name", brightness, modes)

    @Test
    fun kindsFollowTheDomain() {
        assertEquals(
            EntityInfo.KIND_LIGHT,
            WatchSync.entityInfo("light.a", e("light.a", "on", 255, listOf("brightness"))).kind
        )
        assertEquals(true, WatchSync.entityInfo("light.a", e("light.a", "on", 255, listOf("brightness"))).dim)
        assertEquals(EntityInfo.KIND_SWITCH, WatchSync.entityInfo("switch.a", e("switch.a", "on")).kind)
        assertEquals(false, WatchSync.entityInfo("switch.a", e("switch.a", "on")).dim)
        assertEquals(EntityInfo.KIND_LOCK, WatchSync.entityInfo("lock.a", e("lock.a", "locked")).kind)
        assertEquals(false, WatchSync.entityInfo("lock.a", e("lock.a", "locked")).dim)
    }

    @Test
    fun colorFlagsOnlyForLightsThatHaveThem() {
        val rgb = WatchSync.entityInfo("light.a", e("light.a", "on", 255, listOf("color_temp", "hs")))
        assertEquals(true to true, rgb.ct to rgb.rgb)
        val ct = WatchSync.entityInfo("light.b", e("light.b", "on", 255, listOf("color_temp")))
        assertEquals(true to null, ct.ct to ct.rgb)
        val plain = WatchSync.entityInfo("light.c", e("light.c", "on", 255, listOf("brightness")))
        assertEquals(null to null, plain.ct to plain.rgb) // omitted on the wire
        val sw = WatchSync.entityInfo("switch.a", e("switch.a", "on", null, listOf("hs")))
        assertEquals(null to null, sw.ct to sw.rgb)
    }

    @Test
    fun watchNameReplacesHaName() {
        assertEquals("Office", WatchSync.entityInfo("light.a", e("light.a", "on"), alias = "Office").name)
        assertEquals("Name", WatchSync.entityInfo("light.a", e("light.a", "on")).name)
        assertEquals("Garage", WatchSync.entityInfo("switch.g", null, alias = "Garage").name)
    }

    @Test
    fun lockStates() {
        assertEquals(
            StateUpdate(0, "lock.a", on = true, st = "locked"),
            WatchSync.stateOf("lock.a", e("lock.a", "locked"))
        )
        assertEquals(
            StateUpdate(0, "lock.a", on = false, st = "jammed"),
            WatchSync.stateOf("lock.a", e("lock.a", "jammed"))
        )
        assertEquals(
            StateUpdate(0, "lock.a", on = false, st = StateUpdate.LOCK_UNAVAILABLE),
            WatchSync.stateOf("lock.a", e("lock.a", "unknown"))
        )
    }

    @Test
    fun switchStatesHaveNoBrightness() {
        assertEquals(StateUpdate(0, "switch.a", on = true), WatchSync.stateOf("switch.a", e("switch.a", "on")))
        assertEquals(StateUpdate(0, "switch.a", on = false), WatchSync.stateOf("switch.a", e("switch.a", "off")))
    }
}
