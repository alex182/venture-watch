package com.venturewatch.companion

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.venturewatch.companion.ui.settings.NotificationSettingsSection
import com.venturewatch.companion.ui.theme.VentureTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationSettingsTest {
    @get:Rule
    val rule = createComposeRule()

    @Before
    fun enableChecks() {
        rule.enableAccessibilityChecks()
    }

    private fun show(fontScale: Float = 1f, onTtl: (Int) -> Unit = {}, onPhone: (Boolean) -> Unit = {}) {
        rule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale)) {
                VentureTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        NotificationSettingsSection(false, 30, onPhone, onTtl)
                    }
                }
            }
        }
    }

    @Test
    fun choicesAreLargeAndSayWhatIsSelected() {
        val picked = mutableListOf<Int>()
        val phone = mutableListOf<Boolean>()
        show(onTtl = { picked += it }, onPhone = { phone += it })
        rule.onNodeWithText("30 minutes").assertIsSelected()
        rule.onNodeWithText("1 hour").assertHeightIsAtLeast(56.dp).performClick()
        assertEquals(listOf(60), picked)
        rule.onNodeWithText("Also show on this phone").assertIsOff().performClick()
        assertEquals(listOf(true), phone)
        rule.onNodeWithText("up to 20", substring = true).assertExists()
    }

    @Test
    fun worksAtDoubleFontSize() {
        show(fontScale = 2f)
        rule.onNode(hasScrollAction()).performScrollToNode(hasText("2 hours"))
        rule.onNodeWithText("2 hours").assertHeightIsAtLeast(56.dp)
    }
}
