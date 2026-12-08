package com.venturewatch.companion

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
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
import com.venturewatch.companion.diag.LogCategory
import com.venturewatch.companion.diag.LogEntry
import com.venturewatch.companion.ui.log.LogActions
import com.venturewatch.companion.ui.log.LogFilter
import com.venturewatch.companion.ui.log.LogScreen
import com.venturewatch.companion.ui.log.LogUiState
import com.venturewatch.companion.ui.theme.VentureTheme
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LogScreenTest {
    @get:Rule
    val rule = createComposeRule()

    @Before
    fun enableChecks() {
        rule.enableAccessibilityChecks()
    }

    private val entries = listOf(
        LogEntry(1_000, LogCategory.Ha, "Home Assistant connected"),
        LogEntry(2_000, LogCategory.Command, "from watch: cmd toggle light.kitchen"),
        LogEntry(3_000, LogCategory.Error, "cmd toggle light.kitchen (Kitchen) failed: ha_offline")
    )

    private var shared = 0

    private fun show(fontScale: Float = 1f) {
        rule.setContent {
            var filter by remember { mutableStateOf(LogFilter.All) }
            var hide by remember { mutableStateOf(true) }
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale)) {
                VentureTheme {
                    LogScreen(
                        LogUiState(entries, filter, hide),
                        LogActions(
                            onFilter = { filter = it },
                            onHideHostChange = { hide = it },
                            onShare = { shared++ },
                            onClear = {}
                        ),
                        zone = ZoneOffset.UTC
                    )
                }
            }
        }
    }

    @Test
    fun filtersByCategoryWithLargeChoices() {
        show()
        rule.onNodeWithText("Everything").assertIsSelected().assertHeightIsAtLeast(56.dp)
        rule.onNodeWithText("Showing 3 of 3 events, newest first").assertIsDisplayed()
        rule.onNodeWithText("Errors").assertIsNotSelected().assertHeightIsAtLeast(56.dp).performClick()
        rule.onNodeWithText("Errors").assertIsSelected()
        rule.onNodeWithText("Showing 1 of 3 events, newest first").assertIsDisplayed()
        rule.onNode(hasScrollAction()).performScrollToNode(hasText("failed: ha_offline", substring = true))
        // The category is in words on every line, not only in color.
        rule.onNodeWithText("00:00:03 · Errors").assertIsDisplayed()
        rule.onNodeWithText("Home Assistant connected").assertDoesNotExist()
    }

    @Test
    fun shareButtonIsLargeAndWorks() {
        show()
        rule.onNodeWithText("Share log").assertHeightIsAtLeast(56.dp).performClick()
        assertEquals(1, shared)
    }

    @Test
    fun usableAtDoubleFontSize() {
        show(fontScale = 2f)
        rule.onNode(hasScrollAction()).performScrollToNode(hasText("Clear log"))
        rule.onNodeWithText("Clear log").assertIsDisplayed()
        rule.onNode(hasScrollAction()).performScrollToNode(hasText("Home Assistant connected"))
        rule.onNodeWithText("Home Assistant connected").assertIsDisplayed()
    }
}
