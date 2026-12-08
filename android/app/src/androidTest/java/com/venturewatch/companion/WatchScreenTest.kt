package com.venturewatch.companion

import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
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
import com.venturewatch.companion.data.TransportKind
import com.venturewatch.companion.ui.theme.VentureTheme
import com.venturewatch.companion.ui.watch.BleUi
import com.venturewatch.companion.ui.watch.ScanUi
import com.venturewatch.companion.ui.watch.VirtualWatchActions
import com.venturewatch.companion.ui.watch.VirtualWatchContent
import com.venturewatch.companion.ui.watch.WatchActions
import com.venturewatch.companion.ui.watch.WatchContent
import com.venturewatch.protocol.EntityInfo
import com.venturewatch.protocol.Notify
import com.venturewatch.protocol.StateUpdate
import com.venturewatch.protocol.Time
import com.venturewatch.transport.WatchInfo
import com.venturewatch.transport.WatchLinkState
import com.venturewatch.transport.ble.ScanHit
import com.venturewatch.transport.fake.VirtualWatchState
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WatchScreenTest {
    @get:Rule
    val rule = createComposeRule()

    @Before
    fun enableChecks() {
        rule.enableAccessibilityChecks()
    }

    private fun content(fontScale: Float = 1f, body: @androidx.compose.runtime.Composable () -> Unit) {
        rule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale)) { VentureTheme { body() } }
        }
    }

    @Test
    fun connectedWatchShowsInfoAndDebugChoice() {
        val picked = mutableListOf<TransportKind>()
        val info = WatchInfo("Virtual Watch", 1, "virtual-1", 87)
        content {
            WatchContent(
                WatchLinkState.Connected(info),
                TransportKind.Virtual,
                true,
                WatchActions(selectKind = {
                    picked +=
                        it
                })
            )
        }
        rule.onNodeWithText("Connected to Virtual Watch", substring = true).assertExists()
        rule.onNodeWithText("Battery 87 percent", substring = true).assertExists()
        rule.onNodeWithText("Virtual watch in this app").assertIsSelected()
        rule.onNodeWithText("Bluetooth watch").assertHeightIsAtLeast(56.dp).performClick()
        assertEquals(listOf(TransportKind.Bluetooth), picked)
    }

    @Test
    fun failureIsSpelledOut() {
        content { WatchContent(WatchLinkState.Failed("No answer."), TransportKind.Bluetooth, false, WatchActions()) }
        rule.onNodeWithText("Could not connect. No answer.").assertExists()
        rule.onNodeWithText("Testing (debug build only)").assertDoesNotExist()
    }

    @Test
    fun bluetoothAsksForPermissionWithAReason() {
        var asked = false
        content {
            WatchContent(
                WatchLinkState.Disconnected,
                TransportKind.Bluetooth,
                false,
                WatchActions(requestPermission = { asked = true }),
                ble = BleUi(permissionGranted = false, permissionDenied = true)
            )
        }
        rule.onNodeWithText("It does not use your location", substring = true).assertExists()
        rule.onNodeWithText("Allow Bluetooth").assertHeightIsAtLeast(56.dp).performClick()
        assertEquals(true, asked)
        rule.onNodeWithText("Open app settings").assertExists()
    }

    @Test
    fun scanResultsAreLargeLabelledButtons() {
        val picked = mutableListOf<ScanHit>()
        val hit = ScanHit("F0:F1:F2:F3:F4:F5", "Venture Watch", -52)
        content(fontScale = 2f) {
            WatchContent(
                WatchLinkState.Disconnected,
                TransportKind.Bluetooth,
                false,
                WatchActions(connectTo = { picked += it }),
                ble = BleUi(permissionGranted = true),
                scan = ScanUi(scanning = true, hits = listOf(hit))
            )
        }
        rule.onNodeWithText("Searching for watches…").assertExists()
        rule.onNode(hasScrollAction()).performScrollToNode(hasText("Connect to Venture Watch"))
        rule.onNodeWithText("Strong signal (-52 dBm)", substring = true).assertExists()
        rule.onNodeWithText("Connect to Venture Watch").performClick()
        assertEquals(listOf(hit), picked)
    }

    @Test
    fun bluetoothOffAndPairingAreSpelledOut() {
        content {
            WatchContent(
                WatchLinkState.Pairing,
                TransportKind.Bluetooth,
                false,
                WatchActions(),
                ble = BleUi(permissionGranted = true, bluetoothOn = false)
            )
        }
        rule.onNodeWithText("Confirm pairing", substring = true).assertExists()
        rule.onNodeWithText("Bluetooth is off.").assertExists()
        rule.onNodeWithText("Turn on Bluetooth").assertExists()
    }

    private val watchState = VirtualWatchState(
        connected = true,
        entities = listOf(
            EntityInfo("light.kitchen", "Kitchen", dim = true),
            EntityInfo("light.porch", "Porch", dim = false)
        ),
        states = mapOf("light.kitchen" to StateUpdate(1, "light.kitchen", true, 40)),
        time = Time(1, 1_765_200_000, 0),
        timeReceivedAtMs = 0
    )

    @Test
    fun virtualWatchShowsLightAndSendsCommands() {
        val toggled = mutableListOf<String>()
        content {
            VirtualWatchContent(watchState, 0, VirtualWatchActions(toggle = { toggled += it }), clockMs = { 0 })
        }
        rule.onNodeWithText("13:20").assertExists()
        rule.onNodeWithText("On, 40 percent").assertExists()
        rule.onNode(hasScrollAction()).performScrollToNode(hasText("Turn Kitchen on or off"))
        rule.onNodeWithText("Turn Kitchen on or off").performClick()
        assertEquals(listOf("light.kitchen"), toggled)
        rule.onNodeWithText("Dismiss notification").assertIsNotEnabled()
    }

    @Test
    fun virtualWatchNotificationAtDoubleFont() {
        val s = watchState.copy(
            notifications = listOf(Notify(1, "Front door", "Front door opened", 2, "door", 1)),
            vibrations = 1,
            lastVibrationPrio = 2
        )
        content(fontScale = 2f) { VirtualWatchContent(s, 0, VirtualWatchActions(), clockMs = { 0 }) }
        rule.onNodeWithText("Front door opened").assertExists()
        rule.onNodeWithText("Vibrated (urgent)").assertExists()
        rule.onNode(hasScrollAction()).performScrollToNode(hasText("Simulate losing the link"))
    }
}
