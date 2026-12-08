package com.venturewatch.companion

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.venturewatch.companion.ui.settings.ActionStatus
import com.venturewatch.companion.ui.settings.FormError
import com.venturewatch.companion.ui.settings.SettingsContent
import com.venturewatch.companion.ui.settings.SettingsUiState
import com.venturewatch.companion.ui.theme.VentureTheme
import com.venturewatch.ha.ApiCheck
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsScreenTest {
    @get:Rule
    val rule = createComposeRule()

    @Before
    fun enableChecks() {
        rule.enableAccessibilityChecks()
    }

    private fun show(initial: SettingsUiState, fontScale: Float = 1f): (SettingsUiState) -> Unit {
        var state by mutableStateOf(initial)
        rule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale)) {
                VentureTheme {
                    SettingsContent(
                        state = state,
                        onUrlChange = { state = state.copy(url = it) },
                        onTokenChange = { state = state.copy(tokenInput = it) },
                        onToggleTokenVisible = { state = state.copy(tokenVisible = !state.tokenVisible) },
                        onAllowInsecureHttpChange = { state = state.copy(allowInsecureHttp = it) },
                        onSave = {},
                        onTest = {}
                    )
                }
            }
        }
        return { state = it }
    }

    @Test
    fun revealButtonIsLabelledAndLargeAndFlipsItsLabel() {
        show(SettingsUiState(loaded = true))
        rule.onNodeWithContentDescription("Show token").assertHeightIsAtLeast(56.dp).performClick()
        rule.onNodeWithContentDescription("Hide token").assertIsDisplayed()
    }

    @Test
    fun httpSwitchRowIsOneLargeSwitch() {
        show(SettingsUiState(loaded = true, url = "http://homeassistant:8123"))
        val row = rule.onNodeWithText("Allow unencrypted connection (HTTP)", substring = true)
        row.performScrollTo().assertHeightIsAtLeast(56.dp).assertIsOff().performClick()
        row.assertIsOn()
        rule.onNodeWithText("Warning: unencrypted", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun errorsAreExposedToScreenReaders() {
        show(SettingsUiState(loaded = true, url = "http://ha:8123", error = FormError.HttpNotAllowed))
        val message = "This address is unencrypted (http). Use https, or turn on Allow unencrypted connection below."
        rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Error, message)).assertIsDisplayed()
    }

    @Test
    fun testResultIsShownAsAnnouncedStatus() {
        show(SettingsUiState(loaded = true, status = ActionStatus.Tested(ApiCheck.Unauthorized)))
        rule.onNode(hasText("Home Assistant rejected the token", substring = true))
            .performScrollTo()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
    }

    @Test
    fun worksAtDoubleFontSize() {
        show(SettingsUiState(loaded = true, hasStoredToken = true), fontScale = 2f)
        rule.onNodeWithText("Save").performScrollTo().assertHeightIsAtLeast(56.dp).performClick()
        rule.onNodeWithText("Test connection").performScrollTo().assertIsDisplayed()
        rule.onNode(hasContentDescription("Show token")).performScrollTo().assertIsDisplayed()
    }
}
