package com.venturewatch.companion

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasImeAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.venturewatch.companion.data.FavoritesRepository.Companion.MAX_FAVORITES
import com.venturewatch.companion.ui.lights.LightUi
import com.venturewatch.companion.ui.lights.LightsActions
import com.venturewatch.companion.ui.lights.LightsContent
import com.venturewatch.companion.ui.lights.LightsUiState
import com.venturewatch.companion.ui.theme.VentureTheme
import com.venturewatch.ha.HaConnectionState
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LightsScreenTest {
    @get:Rule
    val rule = createComposeRule()

    @Before
    fun enableChecks() {
        rule.enableAccessibilityChecks()
    }

    private fun light(id: String, name: String, on: Boolean, percent: Int? = null, dimmable: Boolean = true) =
        LightUi(id, name, known = true, available = true, isOn = on, dimmable = dimmable, percent = percent)

    private val kitchen = light("light.kitchen", "Kitchen", on = true, percent = 50)
    private val porch = light("light.porch", "Porch", on = false, dimmable = false)
    private val bedroom = light("light.bedroom", "Bedroom", on = false)

    private fun show(state: LightsUiState, actions: LightsActions = LightsActions(), fontScale: Float = 1f) {
        rule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale)) {
                VentureTheme { LightsContent(state, actions) }
            }
        }
    }

    private fun state(favorites: List<LightUi> = listOf(kitchen, porch), others: List<LightUi> = listOf(bedroom)) =
        LightsUiState(
            configured = true,
            connection = HaConnectionState.Connected,
            favorites = favorites,
            others = others
        )

    private fun scrollTo(matcher: SemanticsMatcher) = rule.onNode(hasScrollAction()).performScrollToNode(matcher)

    private fun searchFor(text: String) {
        rule.onNode(hasSetTextAction()).performTextInput(text)
    }

    @Test
    fun favoritesCanBeRenamedForTheWatch() {
        val renamed = mutableListOf<Pair<String, String?>>()
        val named = kitchen.copy(watchName = "Cook")
        show(state(favorites = listOf(named, porch)), LightsActions(rename = { id, n -> renamed += id to n }))
        rule.onNodeWithText("On watch: Cook").assertIsDisplayed()
        scrollTo(hasContentDescription("Name on watch, Porch"))
        rule.onNodeWithContentDescription("Name on watch, Porch").assertHeightIsAtLeast(56.dp).performClick()
        rule.onNodeWithText("Name on watch for Porch").assertExists()
        val nameField = hasSetTextAction() and hasImeAction(ImeAction.Done) // not the search box
        rule.onNode(nameField).performTextClearance()
        rule.onNode(nameField).performTextInput("Front step")
        rule.onNodeWithText("10 of 16 characters").assertExists()
        rule.onNodeWithText("Save").performClick()
        // Kitchen already has a name: the dialog offers to go back to Home Assistant's.
        scrollTo(hasContentDescription("Name on watch, Kitchen"))
        rule.onNodeWithContentDescription("Name on watch, Kitchen").performClick()
        rule.onNodeWithText("Use the Home Assistant name").performClick()
        assertEquals(listOf("light.porch" to "Front step", "light.kitchen" to null), renamed)
    }

    @Test
    fun othersAreFoundBySearchNotListed() {
        val front = LightUi(
            "lock.front_door", "Front Door", known = true, available = true, isOn = true,
            dimmable = false, percent = null, isLock = true, lockState = "locked"
        )
        show(state(others = listOf(bedroom, front)))
        // Not listed until searched for (or "Show all").
        rule.onNodeWithText("Bedroom").assertDoesNotExist()
        rule.onNode(hasSetTextAction()).assertHeightIsAtLeast(56.dp)
        scrollTo(hasText("Show all 2"))
        scrollTo(hasSetTextAction())
        searchFor("front")
        rule.onNodeWithText("1 match").assertIsDisplayed()
        rule.onNode(isToggleable() and hasText("Front Door")).assert(hasStateDescription("Locked"))
        rule.onNodeWithText("Kitchen").assertDoesNotExist()
        // Favorites are found too, and a miss says so.
        rule.onNodeWithContentDescription("Clear search").assertHeightIsAtLeast(56.dp).performClick()
        searchFor("kit")
        rule.onNodeWithText("1 match").assertIsDisplayed()
        rule.onNode(isToggleable() and hasText("Kitchen")).assertIsOn()
        rule.onNodeWithContentDescription("Clear search").performClick()
        searchFor("garage")
        rule.onNodeWithText("Nothing matches", substring = true).assertIsDisplayed()
    }

    @Test
    fun lightRowReadsStateAndToggles() {
        val toggled = mutableListOf<String>()
        show(state(), LightsActions(toggle = { toggled += it }))
        val row = rule.onNode(isToggleable() and hasText("Kitchen") and hasStateDescription("On, 50 percent"))
        row.assertIsOn().assertHeightIsAtLeast(56.dp).performClick()
        assertEquals(listOf("light.kitchen"), toggled)
        rule.onNode(isToggleable() and hasText("Porch")).assertIsOff()
    }

    @Test
    fun brightnessButtonsAreLabelledPerLight() {
        val steps = mutableListOf<Pair<String, Boolean>>()
        show(state(), LightsActions(step = { id, up -> steps += id to up }))
        rule.onNodeWithContentDescription("Brighter, Kitchen").assertHeightIsAtLeast(56.dp).performClick()
        rule.onNodeWithContentDescription("Dimmer, Kitchen").performClick()
        assertEquals(listOf("light.kitchen" to true, "light.kitchen" to false), steps)
        rule.onNode(hasContentDescription("Brightness, Kitchen") and hasStateDescription("50 percent")).assertExists()
        // On/off-only lights have no brightness controls.
        rule.onNodeWithContentDescription("Brighter, Porch").assertDoesNotExist()
    }

    @Test
    fun favoritesHaveMoveButtonsAndTalkBackActions() {
        val moves = mutableListOf<Pair<String, Int>>()
        show(state(), LightsActions(move = { id, d -> moves += id to d }))
        rule.onNodeWithText("On your watch (2 of $MAX_FAVORITES)").assertIsDisplayed()
        rule.onNodeWithContentDescription("Move up, Kitchen").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Move down, Kitchen").performClick()
        assertEquals(listOf("light.kitchen" to 1), moves)
        // The Porch card offers "Move up" (not "Move down": it is last) as a custom action.
        val porchCard = SemanticsMatcher("has custom actions [Move up]") { node ->
            node.config.getOrElseNullable(SemanticsActions.CustomActions) { null }?.map { it.label } ==
                listOf("Move up")
        }
        rule.onNode(porchCard).assertExists()
    }

    @Test
    fun fullWatchDisablesAddingAndExplainsWhy() {
        val full = (1..MAX_FAVORITES).map { light("light.l$it", "Lamp $it", on = false, dimmable = false) }
        show(state(favorites = full))
        searchFor("bed")
        val addBedroom =
            hasText("Show on watch") and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ToggleableState,
                    androidx.compose.ui.state.ToggleableState.Off
                )
        scrollTo(hasText("Bedroom"))
        scrollTo(addBedroom)
        rule.onNode(addBedroom).assertIsNotEnabled()
        scrollTo(hasText("Your watch is full", substring = true))
    }

    @Test
    fun largeTextStillPassesChecks() {
        show(state(), fontScale = 2f)
        scrollTo(hasText("Other lights, switches and locks"))
        scrollTo(hasText("Show all 1"))
        rule.onNodeWithText("Show all 1").assertHeightIsAtLeast(56.dp).performClick()
        scrollTo(hasText("Bedroom"))
        rule.onNode(isToggleable() and hasText("Bedroom")).assert(hasStateDescription("Off"))
    }

    @Test
    fun notConfiguredPointsToSettings() {
        var opened = false
        show(LightsUiState(configured = false), LightsActions(openSettings = { opened = true }))
        rule.onNodeWithText("Open Settings", substring = true).performClick()
        assertEquals(true, opened)
    }
}
