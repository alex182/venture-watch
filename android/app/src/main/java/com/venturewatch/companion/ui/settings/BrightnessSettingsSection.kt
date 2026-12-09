package com.venturewatch.companion.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.venturewatch.companion.R
import com.venturewatch.companion.brightness.BrightnessSetting
import com.venturewatch.companion.brightness.WatchBrightnessMath
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.SwitchRow
import com.venturewatch.companion.ui.theme.VentureColors
import kotlin.math.roundToInt

/**
 * Settings → Watch brightness: automatic (the phone's light sensor) or by hand. Moving the
 * slider sets it by hand. The watch can change both; this shows what it has now.
 */
@Composable
fun BrightnessSettingsSection(
    setting: BrightnessSetting,
    hasSensor: Boolean,
    lux: Float?,
    onAutoChange: (Boolean) -> Unit,
    onManual: (Int) -> Unit
) {
    Text(
        stringResource(R.string.settings_section_brightness),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.semantics { heading() }
    )
    BodyText(stringResource(R.string.settings_brightness_detail))
    val autoDetail = when {
        !hasSensor -> stringResource(R.string.settings_brightness_no_sensor)

        lux != null -> stringResource(
            R.string.settings_brightness_auto_now,
            lux.roundToInt(),
            WatchBrightnessMath.levelFor(lux)
        )

        else -> stringResource(R.string.settings_brightness_auto_detail)
    }
    SwitchRow(
        title = stringResource(R.string.settings_brightness_auto),
        detail = autoDetail,
        checked = setting.auto,
        onCheckedChange = onAutoChange
    )
    // The slider moves freely; the level is saved (and sent) when the finger lifts.
    var dragging by remember(setting.manualPct) { mutableFloatStateOf(setting.manualPct.toFloat()) }
    val label = stringResource(R.string.settings_brightness_manual, dragging.roundToInt())
    Text(label, style = MaterialTheme.typography.titleMedium)
    Slider(
        value = dragging,
        onValueChange = { dragging = it },
        onValueChangeFinished = { onManual(dragging.roundToInt()) },
        valueRange = WatchBrightnessMath.MIN_PCT.toFloat()..100f,
        steps = (100 - WatchBrightnessMath.MIN_PCT) / 5 - 1,
        colors = SliderDefaults.colors(thumbColor = VentureColors.Focus, activeTrackColor = VentureColors.Focus),
        modifier = Modifier.semantics { stateDescription = label }
    )
    if (setting.auto) BodyText(stringResource(R.string.settings_brightness_slider_hint))
}
