package com.venturewatch.companion.ui.log

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.venturewatch.companion.R
import com.venturewatch.companion.diag.LogCategory
import com.venturewatch.companion.diag.LogEntry
import com.venturewatch.companion.ui.components.BigButton
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.SwitchRow
import com.venturewatch.companion.ui.components.highVisibilityFocus
import com.venturewatch.companion.ui.theme.MinTouchTarget
import com.venturewatch.companion.ui.theme.VentureColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Which lines the Log tab shows. [category] null means all. */
enum class LogFilter(val category: LogCategory?) {
    All(null),
    Ha(LogCategory.Ha),
    Watch(LogCategory.Watch),
    Notify(LogCategory.Notify),
    Command(LogCategory.Command),
    Error(LogCategory.Error);

    fun matches(e: LogEntry) = category == null || e.category == category
}

data class LogUiState(
    /** Oldest first, as kept. */
    val entries: List<LogEntry>,
    val filter: LogFilter,
    val hideHost: Boolean
)

data class LogActions(
    val onFilter: (LogFilter) -> Unit,
    val onHideHostChange: (Boolean) -> Unit,
    val onShare: () -> Unit,
    val onClear: () -> Unit
)

@Composable
fun categoryLabel(c: LogCategory): String = stringResource(
    when (c) {
        LogCategory.Ha -> R.string.log_cat_ha
        LogCategory.Watch -> R.string.log_cat_watch
        LogCategory.Notify -> R.string.log_cat_notify
        LogCategory.Command -> R.string.log_cat_command
        LogCategory.Error -> R.string.log_cat_error
    }
)

@Composable
private fun filterLabel(f: LogFilter): String =
    f.category?.let { categoryLabel(it) } ?: stringResource(R.string.log_filter_all)

private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LogScreen(state: LogUiState, actions: LogActions, zone: ZoneId = ZoneId.systemDefault()) {
    val shown = state.entries.asReversed().filter(state.filter::matches) // newest first
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Text(
                stringResource(R.string.nav_log),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.semantics { heading() }
            )
        }
        item { BodyText(stringResource(R.string.log_intro)) }
        item {
            Text(
                stringResource(R.string.log_filter_heading),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() }
            )
        }
        item {
            FlowRow(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LogFilter.entries.forEach { f ->
                    val selected = f == state.filter
                    FilterChip(
                        selected = selected,
                        onClick = { actions.onFilter(f) },
                        label = { Text(filterLabel(f), style = MaterialTheme.typography.labelLarge) },
                        // The check mark shows the choice without relying on color.
                        leadingIcon = if (selected) {
                            { Icon(Icons.Outlined.Check, contentDescription = null) }
                        } else {
                            null
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            labelColor = MaterialTheme.colorScheme.onSurface,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier
                            .heightIn(min = MinTouchTarget)
                            .highVisibilityFocus(cornerRadius = 8.dp)
                            .semantics { role = Role.RadioButton }
                    )
                }
            }
        }
        item {
            SwitchRow(
                title = stringResource(R.string.log_hide_host_label),
                detail = stringResource(R.string.log_hide_host_detail),
                checked = state.hideHost,
                onCheckedChange = actions.onHideHostChange
            )
        }
        item {
            BigButton(
                text = stringResource(R.string.log_share),
                onClick = actions.onShare,
                icon = Icons.Outlined.Share
            )
        }
        item {
            OutlinedButton(
                onClick = actions.onClear,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = MinTouchTarget)
                    .highVisibilityFocus(cornerRadius = 28.dp)
            ) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = null)
                Text(
                    stringResource(R.string.log_clear),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        }
        item {
            Text(
                if (shown.isEmpty()) {
                    stringResource(R.string.log_empty)
                } else {
                    stringResource(R.string.log_count, shown.size, state.entries.size)
                },
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() }
            )
        }
        items(shown) { e ->
            LogRow(e, zone)
        }
    }
}

@Composable
private fun LogRow(e: LogEntry, zone: ZoneId) {
    val time = timeFormat.format(Instant.ofEpochMilli(e.atMs).atZone(zone))
    val label = categoryLabel(e.category)
    val isError = e.category == LogCategory.Error
    // One TalkBack stop per line: "21:09:28, Commands, from watch: cmd toggle light.bedroom".
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        Text(
            "$time · $label",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (isError) FontWeight.Bold else FontWeight.SemiBold,
            color = if (isError) VentureColors.Error else VentureColors.OnSurfaceVariant
        )
        Text(e.text, style = MaterialTheme.typography.bodyMedium)
        HorizontalDivider(Modifier.padding(top = 12.dp))
    }
}
