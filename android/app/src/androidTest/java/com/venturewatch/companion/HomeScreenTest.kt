package com.venturewatch.companion

import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.venturewatch.companion.bridge.LastCommand
import com.venturewatch.companion.bridge.LastNotification
import com.venturewatch.companion.ui.home.HomeActions
import com.venturewatch.companion.ui.home.HomeScreen
import com.venturewatch.companion.ui.home.HomeSystemState
import com.venturewatch.companion.ui.home.HomeUiState
import com.venturewatch.companion.ui.theme.VentureTheme
import com.venturewatch.ha.HaConnectionState
import com.venturewatch.protocol.Ack
import com.venturewatch.transport.WatchInfo
import com.venturewatch.transport.WatchLinkState
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HomeScreenTest {
    @get:Rule
    val rule = createComposeRule()

    @Before
    fun enableChecks() {
        rule.enableAccessibilityChecks()
    }

    private val running = HomeUiState(
        ha = HaConnectionState.Connected,
        haConfigured = true,
        watch = WatchLinkState.Connected(WatchInfo("VentureWatch-8CFE", 1, "0.1.0", 80)),
        watchChosen = true,
        bridgeRunning = true,
        lastNotification = LastNotification("Front door", 0L),
        lastCommand = LastCommand("Kitchen", "Toggle", ok = false, error = Ack.ERR_BUSY, atMs = 0L)
    )

    private fun show(
        state: HomeUiState,
        system: HomeSystemState = HomeSystemState(),
        fontScale: Float = 1f,
        actions: HomeActions = HomeActions()
    ) {
        rule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale)) {
                VentureTheme { HomeScreen(state, system, actions) }
            }
        }
    }

    @Test
    fun runningBridgeShowsLiveStatusInWords() {
        show(running)
        rule.onNodeWithText("Keep the watch connected").assertIsOn().assertHeightIsAtLeast(56.dp)
        rule.onNodeWithText("Connected", substring = false).assertExists()
        rule.onNodeWithText("Connected to VentureWatch-8CFE").assertExists()
        rule.onNodeWithText("Front door, at", substring = true).assertExists()
        rule.onNodeWithText("Kitchen at", substring = true).assertExists()
        rule.onNodeWithText("can't handle watch buttons yet", substring = true).assertExists()
    }

    @Test
    fun switchStartsAndStops() {
        val calls = mutableListOf<Boolean>()
        show(HomeUiState(haConfigured = true), actions = HomeActions(setBridge = { calls += it }))
        rule.onNodeWithText("Keep the watch connected").assertIsOff().performClick()
        assertEquals(listOf(true), calls)
    }

    @Test
    fun batteryAndPermissionProblemsAreExplained() {
        var allowed = false
        show(
            running,
            HomeSystemState(batteryExempt = false, localNetworkMissing = true),
            actions = HomeActions(allowBackground = { allowed = true })
        )
        rule.onNodeWithText("Android may stop the connection", substring = true).assertExists()
        rule.onNodeWithText("Allow local network").assertExists()
        rule.onNodeWithText("Allow running in the background").assertHeightIsAtLeast(56.dp).performClick()
        assertEquals(true, allowed)
    }

    @Test
    fun notSetUpPointsToSettings() {
        show(HomeUiState(), HomeSystemState(permissionDenied = true))
        rule.onNodeWithText("Not set up", substring = true).assertExists()
        rule.onNodeWithText("No watch chosen", substring = true).assertExists()
        rule.onNodeWithText("allow Nearby devices", substring = true).assertExists()
    }

    @Test
    fun worksAtDoubleFontSize() {
        show(running, HomeSystemState(batteryExempt = false), fontScale = 2f)
        rule.onNode(hasScrollAction()).performScrollToNode(hasText("Start when the phone starts"))
        rule.onNodeWithText("Start when the phone starts").assertHeightIsAtLeast(56.dp)
    }
}
