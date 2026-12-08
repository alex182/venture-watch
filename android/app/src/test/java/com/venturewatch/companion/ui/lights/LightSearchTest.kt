package com.venturewatch.companion.ui.lights

import org.junit.Assert.assertEquals
import org.junit.Test

class LightSearchTest {
    private fun ui(id: String, name: String) =
        LightUi(id, name, known = true, available = true, isOn = false, dimmable = false, percent = null)

    private val all = listOf(
        ui("light.kitchen", "Kitchen"),
        ui("lock.front_door_deadbolt", "_FrontDoor"),
        ui("switch.attic_fan_switch_0", "attic fan"),
        ui("light.alex_office_lights_group", "Office Lights")
    )

    private fun find(q: String) = all.filter { it.matches(q) }.map { it.entityId }

    @Test
    fun matchesNameOrIdIgnoringCase() {
        assertEquals(listOf("light.kitchen"), find("KIT"))
        assertEquals(listOf("lock.front_door_deadbolt"), find("deadbolt"))
        assertEquals(listOf("lock.front_door_deadbolt"), find("front lock"))
        assertEquals(listOf("switch.attic_fan_switch_0"), find("fan"))
        assertEquals(listOf("light.kitchen", "light.alex_office_lights_group"), find("light"))
    }

    @Test
    fun everyWordMustMatchAndBlankFindsNothing() {
        assertEquals(listOf("light.alex_office_lights_group"), find("office light"))
        assertEquals(emptyList<String>(), find("office fan"))
        assertEquals(emptyList<String>(), find("   "))
    }
}
