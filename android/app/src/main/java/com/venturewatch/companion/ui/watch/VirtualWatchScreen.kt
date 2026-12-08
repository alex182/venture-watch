package com.venturewatch.companion.ui.watch

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.venturewatch.companion.R
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.ScreenColumn
import com.venturewatch.companion.ui.components.highVisibilityFocus
import com.venturewatch.companion.ui.theme.MinTouchTarget
import com.venturewatch.companion.ui.theme.VentureColors
import com.venturewatch.protocol.EntityInfo
import com.venturewatch.protocol.Notify
import com.venturewatch.protocol.StateUpdate
import com.venturewatch.transport.fake.VirtualWatchState
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay

/** Watch display colors (section 0: white or yellow on black). */
private val FaceBlack = Color(0xFF000000)
private val FaceWhite = Color(0xFFFFFFFF)
private val FaceYellow = Color(0xFFFFD54F)
private val FaceGrey = Color(0xFFBDBDBD)

class VirtualWatchActions(
    val previousLight: () -> Unit = {},
    val nextLight: () -> Unit = {},
    val toggle: (String) -> Unit = {},
    val dimmer: (String) -> Unit = {},
    val brighter: (String) -> Unit = {},
    val dismiss: () -> Unit = {},
    val dropLink: () -> Unit = {}
)

@Composable
fun VirtualWatchContent(
    state: VirtualWatchState,
    selectedLight: Int,
    actions: VirtualWatchActions,
    clockMs: () -> Long = System::currentTimeMillis
) {
    var now by remember { mutableLongStateOf(clockMs()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = clockMs()
        }
    }
    val light = state.entities.getOrNull(selectedLight.coerceIn(0, (state.entities.size - 1).coerceAtLeast(0)))

    ScreenColumn(title = stringResource(R.string.vw_title)) {
        BodyText(stringResource(R.string.vw_intro))
        WatchFace(state, light?.eid, selectedLight, now)

        SectionHeading(stringResource(R.string.vw_section_buttons))
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val many = state.entities.size > 1
            WatchButton(
                stringResource(R.string.vw_previous_light),
                Icons.AutoMirrored.Outlined.ArrowBack,
                many,
                actions.previousLight
            )
            WatchButton(
                stringResource(R.string.vw_next_light),
                Icons.AutoMirrored.Outlined.ArrowForward,
                many,
                actions.nextLight
            )
            if (light != null) {
                val label = if (light.kind == EntityInfo.KIND_LOCK) R.string.vw_toggle_lock else R.string.vw_toggle
                WatchButton(stringResource(label, light.name), Icons.Outlined.PowerSettingsNew, true) {
                    actions.toggle(light.eid)
                }
                if (light.dim) {
                    WatchButton(stringResource(R.string.vw_dimmer), Icons.Outlined.Remove, true) {
                        actions.dimmer(light.eid)
                    }
                    WatchButton(stringResource(R.string.vw_brighter), Icons.Outlined.Add, true) {
                        actions.brighter(light.eid)
                    }
                }
            }
            WatchButton(
                stringResource(R.string.vw_dismiss),
                Icons.Outlined.Close,
                state.notifications.isNotEmpty(),
                actions.dismiss
            )
        }
        state.lastCommand?.let {
            Text(
                stringResource(R.string.vw_last_command, it),
                style = MaterialTheme.typography.bodyLarge,
                color = if (it == "Sent") VentureColors.Good else VentureColors.Error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            )
        }

        SectionHeading(stringResource(R.string.vw_section_link))
        WatchButton(stringResource(R.string.vw_drop_link), Icons.Outlined.LinkOff, state.connected, actions.dropLink)
    }
}

@Composable
private fun SectionHeading(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.padding(top = 8.dp).semantics {
            heading()
        }
    )
}

/**
 * The 240×240 watch display, scaled to the phone's width. It grows taller rather than
 * clip when the phone's font is large. Real text, so TalkBack reads it.
 */
@Composable
private fun WatchFace(state: VirtualWatchState, lightId: String?, selectedLight: Int, nowMs: Long) {
    val faceLabel = stringResource(R.string.vw_face_label)
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .semantics { contentDescription = faceLabel }
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = maxWidth)
                .background(FaceBlack, RoundedCornerShape(28.dp))
                .border(BorderStroke(3.dp, VentureColors.Outline), RoundedCornerShape(28.dp))
                .padding(20.dp)
        ) {
            val clock = state.localEpochSeconds(nowMs)?.let {
                DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochSecond(it).atOffset(ZoneOffset.UTC))
            } ?: stringResource(R.string.vw_no_time)
            Text(
                clock,
                style = MaterialTheme.typography.displayMedium,
                color = FaceYellow,
                fontWeight = FontWeight.Bold
            )
            Text(
                stringResource(if (state.connected) R.string.vw_link_connected else R.string.vw_link_disconnected),
                style = MaterialTheme.typography.bodyLarge,
                color = FaceGrey
            )
            state.weather?.let { w ->
                val now = listOfNotNull(w.temp?.let { "$it°${w.unit}" }, w.cond).joinToString(" ")
                Text(
                    now,
                    style = MaterialTheme.typography.headlineSmall,
                    color = FaceWhite,
                    fontWeight = FontWeight.Bold
                )
                w.days.take(2).forEach { d ->
                    val temps = if (d.hi != null && d.lo != null) " ${d.hi}°/${d.lo}°" else d.hi?.let { " $it°" } ?: ""
                    Text("${d.d} ${d.cond}$temps", style = MaterialTheme.typography.bodyLarge, color = FaceWhite)
                }
            }
            val note = state.notifications.firstOrNull()
            if (note != null) {
                Notification(note, state)
                if (state.notifications.size > 1) {
                    Text(
                        stringResource(R.string.vw_more_notifications, state.notifications.size - 1),
                        style = MaterialTheme.typography.bodyLarge,
                        color = FaceGrey
                    )
                }
            } else {
                LightLine(state, lightId, selectedLight)
            }
        }
    }
}

@Composable
private fun Notification(note: Notify, state: VirtualWatchState) {
    Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
        Text(
            note.title,
            style = MaterialTheme.typography.headlineSmall,
            color = FaceWhite,
            fontWeight = FontWeight.Bold
        )
        if (note.body.isNotEmpty()) Text(note.body, style = MaterialTheme.typography.bodyLarge, color = FaceWhite)
        if (note.prio >= Notify.PRIO_NORMAL && state.lastVibrationPrio != null) {
            val prio = stringResource(
                if (note.prio >=
                    Notify.PRIO_URGENT
                ) {
                    R.string.vw_prio_urgent
                } else {
                    R.string.vw_prio_normal
                }
            )
            Text(stringResource(R.string.vw_buzz, prio), style = MaterialTheme.typography.bodyLarge, color = FaceYellow)
        }
    }
}

@Composable
private fun LightLine(state: VirtualWatchState, lightId: String?, selectedLight: Int) {
    val info = state.entities.firstOrNull { it.eid == lightId }
    if (info == null) {
        Text(stringResource(R.string.vw_no_lights), style = MaterialTheme.typography.bodyLarge, color = FaceWhite)
        return
    }
    val s = state.states[info.eid]
    val status = when {
        s == null -> "…"

        info.kind == EntityInfo.KIND_LOCK -> when (s.st) {
            StateUpdate.LOCK_LOCKED -> stringResource(R.string.locks_state_locked)
            StateUpdate.LOCK_LOCKING -> stringResource(R.string.locks_state_locking)
            StateUpdate.LOCK_UNLOCKING -> stringResource(R.string.locks_state_unlocking)
            StateUpdate.LOCK_JAMMED -> stringResource(R.string.locks_state_jammed)
            StateUpdate.LOCK_OPEN -> stringResource(R.string.locks_state_open)
            StateUpdate.LOCK_UNAVAILABLE -> stringResource(R.string.lights_state_unavailable)
            else -> stringResource(R.string.locks_state_unlocked)
        }

        s.on && s.bri != null -> stringResource(R.string.lights_state_on_percent, s.bri!!)

        s.on -> stringResource(R.string.lights_state_on)

        else -> stringResource(R.string.lights_state_off)
    }
    Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
        Text(info.name, style = MaterialTheme.typography.headlineSmall, color = FaceWhite, fontWeight = FontWeight.Bold)
        Text(
            status,
            style = MaterialTheme.typography.headlineSmall,
            color = if (s?.on ==
                true
            ) {
                FaceYellow
            } else {
                FaceWhite
            }
        )
        if (state.confirmUnlock == info.eid) {
            Text(
                stringResource(R.string.vw_press_again_unlock),
                style = MaterialTheme.typography.headlineSmall,
                color = FaceYellow,
                fontWeight = FontWeight.Bold
            )
        }
        if (state.sending == info.eid) {
            Text(stringResource(R.string.vw_sending), style = MaterialTheme.typography.bodyLarge, color = FaceGrey)
        }
        Text(
            stringResource(R.string.vw_light_position, selectedLight + 1, state.entities.size),
            style = MaterialTheme.typography.bodyLarge,
            color = FaceGrey
        )
    }
}

@Composable
private fun WatchButton(label: String, icon: ImageVector, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .heightIn(min = MinTouchTarget)
            .highVisibilityFocus(cornerRadius = 28.dp)
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}
