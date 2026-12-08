package com.venturewatch.companion

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.venturewatch.companion.ui.VentureApp
import com.venturewatch.companion.ui.theme.VentureTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs with Compose accessibility checks (ATF) enabled: every interaction also
 * checks touch target size, contrast, labels, etc. and fails on errors.
 */
@RunWith(AndroidJUnit4::class)
class NavigationAccessibilityTest {
    @get:Rule
    val rule = createComposeRule()

    private val tabs = listOf("Home", "Lights", "Watch", "Log", "Settings")

    @Before
    fun enableChecks() {
        rule.enableAccessibilityChecks()
    }

    private val isTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

    private fun heading(text: String) = rule.onAllNodesWithText(text).filter(isHeading()).onFirst()

    @Test
    fun bottomBarReachesAllFiveScreens() {
        rule.setContent { VentureTheme { VentureApp() } }
        heading("Home").assertIsDisplayed()
        for (tab in tabs.reversed()) {
            // Nav tabs have the Tab role; the Log screen's "Watch" filter chip is selectable too.
            val navItem = rule.onAllNodesWithText(tab).filter(isSelectable() and isTab).onFirst()
            navItem.assertHeightIsAtLeast(56.dp)
            navItem.performClick()
            heading(tab).assertIsDisplayed()
            navItem.assertIsSelected()
        }
    }

    @Test
    fun largeTextSwitchesToMenuAndReachesAllScreens() {
        rule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                VentureTheme { VentureApp() }
            }
        }
        heading("Home").assertIsDisplayed()
        for (tab in tabs.drop(1)) {
            rule.onNodeWithText("Menu", substring = true).assertHeightIsAtLeast(56.dp).performClick()
            heading("Go to").assertIsDisplayed()
            rule.onAllNodesWithText(tab).filter(!isHeading()).onFirst().performClick()
            heading(tab).assertIsDisplayed()
            // Reopen: the screen we're on is marked "(current)" and selected.
            rule.onNodeWithText("Menu", substring = true).performClick()
            rule.onNodeWithText("$tab (current)").assertIsSelected()
            rule.onNodeWithText("Close menu").performClick()
        }
    }
}
