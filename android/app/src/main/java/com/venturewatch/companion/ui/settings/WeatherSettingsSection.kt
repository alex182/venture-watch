package com.venturewatch.companion.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.venturewatch.companion.R
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.highVisibilityFocus
import com.venturewatch.companion.ui.theme.MinTouchTarget
import com.venturewatch.companion.ui.theme.VentureColors
import com.venturewatch.protocol.Weather

/** One `weather.*` entity the user can pick. */
data class WeatherChoice(val entityId: String, val name: String)

/**
 * Settings → Weather on the watch: pick the HA weather entity shown on the watch's clock
 * screen, or none. [report] is what the watch is sent now, shown as a check.
 */
@Composable
fun WeatherSettingsSection(
    choices: List<WeatherChoice>,
    selected: String?,
    report: Weather?,
    haConnected: Boolean,
    onSelect: (String?) -> Unit
) {
    Text(
        stringResource(R.string.settings_section_weather),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.semantics { heading() }
    )
    BodyText(stringResource(R.string.settings_weather_detail))
    // The saved entity stays listed even while HA is offline or no longer has it.
    val options = buildList {
        add(null to stringResource(R.string.settings_weather_none))
        choices.forEach { add(it.entityId to it.name) }
        if (selected != null && choices.none { it.entityId == selected }) add(selected to selected)
    }
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        options.forEach { (id, name) ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = MinTouchTarget)
                    .highVisibilityFocus(cornerRadius = 12.dp)
                    .selectable(selected = id == selected, role = Role.RadioButton, onClick = { onSelect(id) })
                    .padding(vertical = 4.dp)
            ) {
                RadioButton(
                    selected = id == selected,
                    onClick = null,
                    colors = RadioButtonDefaults.colors(
                        selectedColor = VentureColors.Focus,
                        unselectedColor = VentureColors.OnSurfaceVariant
                    )
                )
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(name, style = MaterialTheme.typography.bodyLarge)
                    if (id != null && name != id) {
                        Text(id, style = MaterialTheme.typography.bodyMedium, color = VentureColors.OnSurfaceVariant)
                    }
                }
            }
        }
    }
    if (haConnected && choices.isEmpty()) BodyText(stringResource(R.string.settings_weather_no_entities))
    if (report != null) {
        Text(
            weatherSummary(report),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        )
    }
}

@Composable
private fun weatherSummary(w: Weather): String {
    val now = listOfNotNull(w.temp?.let { "$it°${w.unit}" }, w.cond).joinToString(" ")
    val days = w.days.joinToString("; ") { d ->
        listOfNotNull(d.d, d.cond, if (d.hi != null && d.lo != null) "${d.hi}° / ${d.lo}°" else d.hi?.let { "$it°" })
            .joinToString(", ")
    }
    return if (days.isEmpty()) {
        stringResource(R.string.settings_weather_now, now)
    } else {
        stringResource(R.string.settings_weather_now_and_days, now, days)
    }
}
