package com.venturewatch.companion.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.venturewatch.companion.R
import com.venturewatch.companion.ui.components.BigButton
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.SwitchRow
import com.venturewatch.protocol.Players

/** One Home Assistant media player the user can show on the watch. */
data class TvChoice(val entityId: String, val name: String, val state: String)

/**
 * Settings → TV on the watch: which Home Assistant media players the watch's TV app shows.
 * [shown] is what it shows now, in order, and [rows] the watch's rows (players with the same
 * name are one row); [automatic] when the user hasn't picked (then the Shields), with a way
 * back to that when they have.
 */
@Composable
fun TvSettingsSection(
    choices: List<TvChoice>,
    shown: List<String>,
    rows: List<List<String>>,
    automatic: Boolean,
    haConnected: Boolean,
    onToggle: (String) -> Unit,
    onAutomatic: () -> Unit
) {
    Text(
        stringResource(R.string.settings_section_tv),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.semantics { heading() }
    )
    BodyText(stringResource(R.string.settings_tv_detail, Players.MAX_ITEMS))
    if (automatic) BodyText(stringResource(R.string.settings_tv_automatic))
    // Shown ones first, in the watch's order; then the others by name.
    val byId = choices.associateBy { it.entityId }
    // Home Assistant may have a hundred players: the others only on request.
    var showAll by rememberSaveable { mutableStateOf(false) }
    val others = choices.filter { it.entityId !in shown }.sortedBy { it.name.lowercase() }
    val list = shown.map { byId[it] ?: TvChoice(it, it, "unavailable") } + if (showAll) others else emptyList()
    for (c in list) {
        val row = rows.indexOfFirst { c.entityId in it }
        SwitchRow(
            title = if (row >= 0) "${row + 1}. ${c.name}" else c.name,
            detail = "${c.entityId} · ${c.state}",
            checked = c.entityId in shown,
            onCheckedChange = { onToggle(c.entityId) }
        )
    }
    if (others.isNotEmpty()) {
        BigButton(
            text = if (showAll) {
                stringResource(R.string.settings_tv_show_fewer)
            } else {
                stringResource(R.string.settings_tv_show_all, others.size)
            },
            onClick = { showAll = !showAll }
        )
    }
    if (haConnected && choices.isEmpty()) BodyText(stringResource(R.string.settings_tv_none))
    if (rows.size >= Players.MAX_ITEMS &&
        shown.any { id -> rows.none { id in it } }
    ) {
        BodyText(stringResource(R.string.settings_tv_too_many, Players.MAX_ITEMS))
    }
    if (!automatic) BigButton(text = stringResource(R.string.settings_tv_reset), onClick = onAutomatic)
}
