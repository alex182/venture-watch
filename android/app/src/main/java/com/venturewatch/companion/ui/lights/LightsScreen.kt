package com.venturewatch.companion.ui.lights

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.DragHandle
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.venturewatch.companion.R
import com.venturewatch.companion.data.FavoritesRepository.Companion.MAX_FAVORITES
import com.venturewatch.companion.ui.LARGE_TEXT_FONT_SCALE
import com.venturewatch.companion.ui.components.BigButton
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.StatusCard
import com.venturewatch.companion.ui.components.StatusTone
import com.venturewatch.companion.ui.components.highVisibilityFocus
import com.venturewatch.companion.ui.theme.MinTouchTarget
import com.venturewatch.companion.ui.theme.VentureColors
import com.venturewatch.ha.HaConnectionState
import com.venturewatch.protocol.Limits.NAME_MAX
import kotlin.math.roundToInt
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

@Composable
fun LightsScreen(vm: LightsViewModel, onOpenSettings: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    LightsContent(
        state = state,
        actions = LightsActions(
            toggle = vm::toggle,
            setPercent = vm::setPercent,
            step = vm::step,
            setFavorite = vm::setFavorite,
            move = vm::move,
            reorder = vm::reorder,
            rename = vm::rename,
            dismissMessage = vm::dismissMessage,
            openSettings = onOpenSettings
        )
    )
}

class LightsActions(
    val toggle: (String) -> Unit = {},
    val setPercent: (String, Int) -> Unit = { _, _ -> },
    val step: (String, Boolean) -> Unit = { _, _ -> },
    val setFavorite: (String, Boolean) -> Unit = { _, _ -> },
    val move: (String, Int) -> Unit = { _, _ -> },
    val reorder: (List<String>) -> Unit = {},
    val rename: (String, String?) -> Unit = { _, _ -> },
    val dismissMessage: () -> Unit = {},
    val openSettings: () -> Unit = {}
)

@Composable
fun LightsContent(state: LightsUiState, actions: LightsActions) {
    val listState = rememberLazyListState()
    // Local copy while dragging; follows the saved order otherwise.
    val savedOrder = state.favorites.map { it.entityId }
    var dragOrder by remember(savedOrder) { mutableStateOf(savedOrder) }
    val reorderState = rememberReorderableLazyListState(listState) { from, to ->
        val fromIdx = dragOrder.indexOf(from.key)
        val toIdx = dragOrder.indexOf(to.key)
        if (fromIdx >= 0 && toIdx >= 0) {
            dragOrder = dragOrder.toMutableList().apply { add(toIdx, removeAt(fromIdx)) }
        }
    }
    val favoritesById = state.favorites.associateBy { it.entityId }
    var query by rememberSaveable { mutableStateOf("") }
    var showAll by rememberSaveable { mutableStateOf(false) }
    val connected = state.connection == HaConnectionState.Connected

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item(key = "title") {
            Text(
                stringResource(R.string.nav_lights),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.semantics { heading() }
            )
        }
        if (!state.configured) {
            item(key = "not-configured") {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    BodyText(stringResource(R.string.lights_empty))
                    BigButton(
                        stringResource(R.string.open_settings),
                        actions.openSettings,
                        icon = Icons.Outlined.Settings
                    )
                }
            }
            return@LazyColumn
        }
        if (!connected) {
            item(key = "connection") { ConnectionCard(state.connection, actions.openSettings) }
        }
        state.message?.let { msg ->
            item(key = "message") { MessageCard(msg, actions.dismissMessage) }
        }
        item(key = "intro") { BodyText(stringResource(R.string.lights_intro, MAX_FAVORITES)) }
        item(key = "search") { SearchField(query, onChange = { query = it }) }
        if (query.isNotBlank()) {
            // Searching: only the matches, favorites first, each with its "Show on watch" box.
            val found = state.favorites.filter { it.matches(query) }.map { it to true } +
                state.others.filter { it.matches(query) }.map { it to false }
            item(key = "search-count") {
                val text = if (found.isEmpty()) {
                    stringResource(R.string.lights_search_none, query.trim())
                } else {
                    pluralStringResource(R.plurals.lights_search_count, found.size, found.size)
                }
                Text(
                    text,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.semantics {
                        heading()
                        liveRegion = LiveRegionMode.Polite
                    }
                )
            }
            items(found, key = { "found:" + it.first.entityId }) { (light, isFavorite) ->
                LightCard(
                    light = light,
                    isFavorite = isFavorite,
                    watchFull = state.watchFull,
                    enabled = connected,
                    actions = actions
                )
            }
            return@LazyColumn
        }
        item(key = "watch-heading") {
            SectionHeading(stringResource(R.string.lights_section_watch, state.favorites.size, MAX_FAVORITES))
        }
        if (state.favorites.isEmpty()) {
            item(key = "watch-empty") { BodyText(stringResource(R.string.lights_watch_empty)) }
        } else {
            item(key = "order-hint") {
                Text(
                    stringResource(R.string.lights_order_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = VentureColors.OnSurfaceVariant
                )
            }
        }
        items(dragOrder.mapNotNull { favoritesById[it] }, key = { it.entityId }) { light ->
            ReorderableItem(reorderState, key = light.entityId) { dragging ->
                val index = dragOrder.indexOf(light.entityId)
                LightCard(
                    light = light,
                    isFavorite = true,
                    watchFull = state.watchFull,
                    enabled = connected,
                    actions = actions,
                    position = index to dragOrder.size,
                    dragging = dragging,
                    dragHandle = {
                        Icon(
                            Icons.Outlined.DragHandle,
                            contentDescription = null,
                            tint = VentureColors.OnSurfaceVariant,
                            modifier = Modifier
                                .size(MinTouchTarget)
                                .padding(12.dp)
                                // TalkBack users reorder with the Move actions instead.
                                .clearAndSetSemantics { }
                                .draggableHandle(onDragStopped = { actions.reorder(dragOrder) })
                        )
                    }
                )
            }
        }
        item(key = "other-heading") { SectionHeading(stringResource(R.string.lights_section_other)) }
        if (state.others.isEmpty() && state.favorites.isEmpty() && connected) {
            item(key = "none") { BodyText(stringResource(R.string.lights_none_in_ha)) }
        }
        if (state.others.isNotEmpty() && !showAll) {
            // No long list to scroll: search for one, or ask for all of them.
            item(key = "other-hint") { BodyText(stringResource(R.string.lights_search_hint, state.others.size)) }
            item(key = "show-all") {
                WideOutlinedButton(stringResource(R.string.lights_show_all, state.others.size)) { showAll = true }
            }
        }
        if (showAll) {
            items(state.others, key = { it.entityId }) { light ->
                LightCard(
                    light = light,
                    isFavorite = false,
                    watchFull = state.watchFull,
                    enabled = connected,
                    actions = actions
                )
            }
            if (state.others.isNotEmpty()) {
                item(key = "hide-all") {
                    WideOutlinedButton(stringResource(R.string.lights_hide_all)) { showAll = false }
                }
            }
        }
    }
}

@Composable
private fun SearchField(query: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onChange,
        label = { Text(stringResource(R.string.lights_search_label)) },
        placeholder = { Text(stringResource(R.string.lights_search_placeholder)) },
        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
        trailingIcon = if (query.isEmpty()) {
            null
        } else {
            {
                IconButton(onClick = { onChange("") }, modifier = Modifier.size(MinTouchTarget)) {
                    Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.lights_search_clear))
                }
            }
        },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = VentureColors.Focus,
            unfocusedBorderColor = VentureColors.Outline,
            focusedLabelColor = VentureColors.Focus,
            unfocusedLabelColor = VentureColors.OnSurfaceVariant,
            focusedPlaceholderColor = VentureColors.OnSurfaceVariant,
            unfocusedPlaceholderColor = VentureColors.OnSurfaceVariant,
            focusedLeadingIconColor = VentureColors.OnSurfaceVariant,
            unfocusedLeadingIconColor = VentureColors.OnSurfaceVariant,
            cursorColor = VentureColors.Focus
        ),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .highVisibilityFocus(cornerRadius = 4.dp)
    )
}

@Composable
private fun WideOutlinedButton(text: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .highVisibilityFocus(cornerRadius = 28.dp)
    ) { Text(text, style = MaterialTheme.typography.labelLarge) }
}

@Composable
private fun SectionHeading(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier
            .padding(top = 8.dp)
            .semantics { heading() }
    )
}

@Composable
private fun ConnectionCard(connection: HaConnectionState, openSettings: () -> Unit) {
    val (value, tone, icon) = when (connection) {
        is HaConnectionState.AuthFailed -> Triple(
            stringResource(R.string.lights_ha_status_auth_failed),
            StatusTone.Error,
            Icons.Outlined.ErrorOutline
        )

        HaConnectionState.Disconnected -> Triple(
            stringResource(R.string.status_not_connected),
            StatusTone.Warning,
            Icons.Outlined.CloudOff
        )

        else -> Triple(stringResource(R.string.lights_ha_status_connecting), StatusTone.Neutral, Icons.Outlined.Sync)
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        StatusCard(stringResource(R.string.status_ha), value, icon, tone)
        if (connection is HaConnectionState.AuthFailed) {
            BigButton(stringResource(R.string.open_settings), openSettings, icon = Icons.Outlined.Settings)
        }
    }
}

@Composable
private fun MessageCard(message: LightsMessage, dismiss: () -> Unit) {
    val text = when (message) {
        is LightsMessage.CommandFailed -> stringResource(R.string.lights_failed, message.lightName)
        LightsMessage.Offline -> stringResource(R.string.lights_offline)
        LightsMessage.WatchFull -> stringResource(R.string.lights_watch_full, MAX_FAVORITES)
    }
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = VentureColors.Surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Assertive }
            ) {
                Icon(Icons.Outlined.ErrorOutline, null, tint = VentureColors.Error, modifier = Modifier.size(32.dp))
                Spacer(Modifier.width(12.dp))
                Text(text, style = MaterialTheme.typography.bodyLarge, color = VentureColors.Error)
            }
            OutlinedButton(
                onClick = dismiss,
                modifier = Modifier
                    .heightIn(min = MinTouchTarget)
                    .highVisibilityFocus(cornerRadius = 28.dp)
            ) { Text(stringResource(R.string.lights_dismiss), style = MaterialTheme.typography.labelLarge) }
        }
    }
}

@Composable
private fun stateText(light: LightUi): String = when {
    !light.known -> stringResource(R.string.lights_state_unknown)

    !light.available -> stringResource(R.string.lights_state_unavailable)

    light.isLock -> when (light.lockState) {
        "locked" -> stringResource(R.string.locks_state_locked)
        "locking" -> stringResource(R.string.locks_state_locking)
        "unlocking" -> stringResource(R.string.locks_state_unlocking)
        "jammed" -> stringResource(R.string.locks_state_jammed)
        "open" -> stringResource(R.string.locks_state_open)
        else -> stringResource(R.string.locks_state_unlocked)
    }

    light.isOn && light.percent != null -> stringResource(R.string.lights_state_on_percent, light.percent)

    light.isOn -> stringResource(R.string.lights_state_on)

    else -> stringResource(R.string.lights_state_off)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LightCard(
    light: LightUi,
    isFavorite: Boolean,
    watchFull: Boolean,
    enabled: Boolean,
    actions: LightsActions,
    position: Pair<Int, Int>? = null,
    dragging: Boolean = false,
    dragHandle: (@Composable () -> Unit)? = null
) {
    val controllable = enabled && light.known && light.available
    val moveUp = stringResource(R.string.lights_move_up)
    val moveDown = stringResource(R.string.lights_move_down)
    val positionText = position?.let { (i, n) -> stringResource(R.string.lights_position, i + 1, n) }
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (dragging) VentureColors.PrimaryContainer else VentureColors.Surface
        ),
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                if (position != null) {
                    val (i, n) = position
                    customActions = buildList {
                        if (i > 0) {
                            add(
                                CustomAccessibilityAction(moveUp) {
                                    actions.move(light.entityId, -1)
                                    true
                                }
                            )
                        }
                        if (i <
                            n - 1
                        ) {
                            add(
                                CustomAccessibilityAction(moveDown) {
                                    actions.move(light.entityId, 1)
                                    true
                                }
                            )
                        }
                    }
                }
            }
    ) {
        Column(Modifier.padding(vertical = 8.dp)) {
            // Whole row is the switch: name + state + switch read as one item.
            val status = stateText(light)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = MinTouchTarget)
                    .toggleable(
                        value = light.isOn,
                        enabled = controllable,
                        role = Role.Switch,
                        onValueChange = { actions.toggle(light.entityId) }
                    )
                    .highVisibilityFocus()
                    .semantics {
                        stateDescription = status
                        liveRegion = LiveRegionMode.Polite
                    }
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                // Large text needs the width; Move up/down do the same job as dragging.
                if (LocalDensity.current.fontScale <= LARGE_TEXT_FONT_SCALE) dragHandle?.invoke()
                Icon(
                    when {
                        light.isSwitch -> Icons.Outlined.PowerSettingsNew
                        !light.isLock -> Icons.Outlined.Lightbulb
                        light.isOn -> Icons.Outlined.Lock
                        else -> Icons.Outlined.LockOpen
                    },
                    contentDescription = null,
                    tint = if (light.isOn) VentureColors.Warning else VentureColors.OnSurfaceVariant,
                    modifier = Modifier.size(32.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(light.name, style = MaterialTheme.typography.titleMedium)
                    if (isFavorite && light.watchName != null) {
                        Text(
                            stringResource(R.string.lights_watch_name_shown, light.watchName),
                            style = MaterialTheme.typography.bodyLarge,
                            color = VentureColors.Focus
                        )
                    }
                    Text(status, style = MaterialTheme.typography.bodyLarge, color = VentureColors.OnSurfaceVariant)
                    if (positionText != null) {
                        Text(
                            positionText,
                            style = MaterialTheme.typography.bodyLarge,
                            color = VentureColors.OnSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = light.isOn,
                    onCheckedChange = null,
                    enabled = controllable,
                    // Shape as well as color: a check when on, a cross when off.
                    thumbContent = {
                        Icon(
                            if (light.isOn) Icons.Outlined.Check else Icons.Outlined.Close,
                            contentDescription = null,
                            tint = if (light.isOn) VentureColors.OnPrimary else VentureColors.Background,
                            modifier = Modifier.size(SwitchDefaults.IconSize)
                        )
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = VentureColors.OnPrimaryContainer,
                        checkedTrackColor = VentureColors.Primary,
                        uncheckedThumbColor = VentureColors.OnSurfaceVariant,
                        uncheckedBorderColor = VentureColors.OnSurfaceVariant
                    )
                )
            }

            if (light.dimmable && light.known) {
                BrightnessRow(light, controllable, actions)
            }

            ShowOnWatchRow(light, isFavorite, watchFull, actions)

            if (isFavorite) WatchNameButton(light, actions)

            if (position != null && position.second > 1) {
                val (i, n) = position
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    MoveButton(moveUp, Icons.Outlined.ArrowUpward, light.name, i > 0) {
                        actions.move(light.entityId, -1)
                    }
                    MoveButton(moveDown, Icons.Outlined.ArrowDownward, light.name, i < n - 1) {
                        actions.move(light.entityId, 1)
                    }
                }
            }
        }
    }
}

/** "Name on watch": opens a dialog to set the name the watch shows for this item. */
@Composable
private fun WatchNameButton(light: LightUi, actions: LightsActions) {
    var editing by rememberSaveable(light.entityId) { mutableStateOf(false) }
    val label = stringResource(R.string.lights_watch_name_button)
    OutlinedButton(
        onClick = { editing = true },
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .heightIn(min = MinTouchTarget)
            .highVisibilityFocus(cornerRadius = 28.dp)
            .semantics { contentDescription = "$label, ${light.name}" }
    ) {
        Icon(Icons.Outlined.Edit, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
    if (editing) {
        WatchNameDialog(
            light = light,
            onSave = { name ->
                actions.rename(light.entityId, name)
                editing = false
            },
            onDismiss = { editing = false }
        )
    }
}

@Composable
private fun WatchNameDialog(light: LightUi, onSave: (String?) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable { mutableStateOf(light.watchName ?: light.name.take(NAME_MAX)) }
    val count = text.codePointCount(0, text.length)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = VentureColors.Surface,
        title = { Text(stringResource(R.string.lights_watch_name_title, light.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                BodyText(stringResource(R.string.lights_watch_name_detail, NAME_MAX))
                OutlinedTextField(
                    value = text,
                    onValueChange = { new ->
                        val clean = new.replace("\n", " ")
                        if (clean.codePointCount(0, clean.length) <= NAME_MAX) text = clean
                    },
                    label = { Text(stringResource(R.string.lights_watch_name_label)) },
                    supportingText = { Text(stringResource(R.string.lights_watch_name_count, count, NAME_MAX)) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = VentureColors.Focus,
                        unfocusedBorderColor = VentureColors.Outline,
                        focusedLabelColor = VentureColors.Focus,
                        unfocusedLabelColor = VentureColors.OnSurfaceVariant,
                        focusedSupportingTextColor = VentureColors.OnSurfaceVariant,
                        unfocusedSupportingTextColor = VentureColors.OnSurfaceVariant,
                        cursorColor = VentureColors.Focus
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = MinTouchTarget)
                        .highVisibilityFocus(cornerRadius = 4.dp)
                )
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                DialogButton(stringResource(R.string.lights_watch_name_save)) {
                    onSave(text.takeIf { it.isNotBlank() && it.trim() != light.name })
                }
                if (light.watchName != null) {
                    DialogButton(stringResource(R.string.lights_watch_name_reset)) { onSave(null) }
                }
                DialogButton(stringResource(R.string.lights_watch_name_cancel), onDismiss)
            }
        }
    )
}

@Composable
private fun DialogButton(text: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier
            .heightIn(min = MinTouchTarget)
            .highVisibilityFocus(cornerRadius = 28.dp)
    ) { Text(text, style = MaterialTheme.typography.labelLarge, color = VentureColors.Focus) }
}

@Composable
private fun BrightnessRow(light: LightUi, enabled: Boolean, actions: LightsActions) {
    // Shows Home Assistant's value, except while the slider is being dragged.
    var dragValue by remember(light.entityId) { mutableStateOf<Float?>(null) }
    val haValue = (light.percent ?: LightsViewModel.STEP).coerceIn(LightsViewModel.STEP, 100).toFloat()
    val shown = dragValue ?: haValue
    val brightnessLabel = stringResource(R.string.lights_brightness, light.name)
    val valueText = if (light.isOn || dragValue != null) {
        stringResource(R.string.lights_brightness_value, shown.roundToInt())
    } else {
        stringResource(R.string.lights_state_off)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 8.dp)
    ) {
        StepButton(Icons.Outlined.Remove, stringResource(R.string.lights_dimmer, light.name), enabled) {
            actions.step(light.entityId, false)
        }
        Slider(
            value = shown,
            onValueChange = { dragValue = (it / 10f).roundToInt() * 10f },
            onValueChangeFinished = {
                dragValue?.let { actions.setPercent(light.entityId, it.roundToInt()) }
                dragValue = null
            },
            valueRange = LightsViewModel.STEP.toFloat()..100f,
            steps = 100 / LightsViewModel.STEP - 2,
            enabled = enabled,
            colors = SliderDefaults.colors(
                thumbColor = VentureColors.Primary,
                activeTrackColor = VentureColors.Primary,
                inactiveTrackColor = VentureColors.OnSurfaceVariant
            ),
            modifier = Modifier
                .weight(1f)
                .heightIn(min = MinTouchTarget)
                .padding(horizontal = 4.dp)
                .highVisibilityFocus()
                .semantics {
                    contentDescription = brightnessLabel
                    stateDescription = valueText
                }
        )
        StepButton(Icons.Outlined.Add, stringResource(R.string.lights_brighter, light.name), enabled) {
            actions.step(light.entityId, true)
        }
    }
}

@Composable
private fun StepButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    FilledTonalIconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .size(MinTouchTarget)
            .highVisibilityFocus(cornerRadius = 28.dp)
    ) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(28.dp))
    }
}

@Composable
private fun ShowOnWatchRow(light: LightUi, isFavorite: Boolean, watchFull: Boolean, actions: LightsActions) {
    val blocked = !isFavorite && watchFull
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = MinTouchTarget)
                .toggleable(
                    value = isFavorite,
                    enabled = !blocked,
                    role = Role.Checkbox,
                    onValueChange = { actions.setFavorite(light.entityId, it) }
                )
                .highVisibilityFocus()
                .padding(horizontal = 16.dp, vertical = 4.dp)
        ) {
            Checkbox(
                checked = isFavorite,
                onCheckedChange = null,
                enabled = !blocked,
                colors = CheckboxDefaults.colors(
                    checkedColor = VentureColors.Primary,
                    checkmarkColor = VentureColors.OnPrimary,
                    uncheckedColor = VentureColors.OnSurfaceVariant
                )
            )
            Spacer(Modifier.width(12.dp))
            Text(
                stringResource(R.string.lights_show_on_watch),
                style = MaterialTheme.typography.bodyLarge,
                color = if (blocked) VentureColors.OnSurfaceVariant else MaterialTheme.colorScheme.onSurface
            )
        }
        if (blocked) {
            Text(
                stringResource(R.string.lights_watch_full, MAX_FAVORITES),
                style = MaterialTheme.typography.bodyMedium,
                color = VentureColors.OnSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
            )
        }
    }
}

@Composable
private fun MoveButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    lightName: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .heightIn(min = MinTouchTarget)
            .highVisibilityFocus(cornerRadius = 28.dp)
            .semantics { contentDescription = "$label, $lightName" }
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}
