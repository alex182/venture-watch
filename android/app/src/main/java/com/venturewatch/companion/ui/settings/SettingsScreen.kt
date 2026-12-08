package com.venturewatch.companion.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.HourglassTop
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.venturewatch.companion.R
import com.venturewatch.companion.ui.components.BigButton
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.ScreenColumn
import com.venturewatch.companion.ui.components.StatusCard
import com.venturewatch.companion.ui.components.StatusTone
import com.venturewatch.companion.ui.components.highVisibilityFocus
import com.venturewatch.companion.ui.theme.MinTouchTarget
import com.venturewatch.companion.ui.theme.VentureColors
import com.venturewatch.ha.ApiCheck
import com.venturewatch.ha.UrlProblem

@Composable
fun SettingsScreen(viewModel: SettingsViewModel, extra: @Composable () -> Unit = {}) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    SettingsContent(
        state = state,
        onUrlChange = viewModel::onUrlChange,
        onTokenChange = viewModel::onTokenChange,
        onToggleTokenVisible = viewModel::onToggleTokenVisible,
        onAllowInsecureHttpChange = viewModel::onAllowInsecureHttpChange,
        onSave = viewModel::save,
        onTest = viewModel::testConnection,
        extra = extra
    )
}

@Composable
fun SettingsContent(
    state: SettingsUiState,
    onUrlChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
    onToggleTokenVisible: () -> Unit,
    onAllowInsecureHttpChange: (Boolean) -> Unit,
    onSave: () -> Unit,
    onTest: () -> Unit,
    /** More sections below the Home Assistant one (T12: watch notifications). */
    extra: @Composable () -> Unit = {}
) {
    ScreenColumn(title = stringResource(R.string.nav_settings)) {
        if (!state.loaded) return@ScreenColumn
        Text(
            stringResource(R.string.settings_section_ha),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.semantics { heading() }
        )

        val urlError = when (state.error) {
            FormError.Url -> stringResource(urlProblemMessage(state.urlProblem))
            FormError.HttpNotAllowed -> stringResource(R.string.settings_error_http_not_allowed)
            else -> null
        }
        OutlinedTextField(
            value = state.url,
            onValueChange = onUrlChange,
            label = { Text(stringResource(R.string.settings_url_label)) },
            placeholder = { Text(stringResource(R.string.settings_url_placeholder)) },
            supportingText = { Text(urlError ?: stringResource(R.string.settings_url_hint)) },
            isError = urlError != null,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            colors = fieldColors(),
            modifier = Modifier
                .fillMaxWidth()
                .highVisibilityFocus(cornerRadius = 4.dp)
                .semantics { if (urlError != null) error(urlError) }
        )

        val tokenError = if (state.error == FormError.TokenMissing) {
            stringResource(R.string.settings_error_token_missing)
        } else {
            null
        }
        val tokenHint = if (state.hasStoredToken) {
            stringResource(R.string.settings_token_saved_hint)
        } else {
            stringResource(R.string.settings_token_hint)
        }
        // The field owns the text and reports every change to the view model. The only
        // write back is clearing it after a save. Copying the view model's (possibly
        // older) value into the field would drop keystrokes typed in between.
        val tokenField = rememberTextFieldState(state.tokenInput)
        LaunchedEffect(tokenField) {
            snapshotFlow { tokenField.text.toString() }.collect { onTokenChange(it) }
        }
        LaunchedEffect(state.status) {
            if (state.status == ActionStatus.Saved && state.tokenInput.isEmpty()) tokenField.clearText()
        }
        OutlinedSecureTextField(
            state = tokenField,
            label = { Text(stringResource(R.string.settings_token_label)) },
            supportingText = { Text(tokenError ?: tokenHint) },
            isError = tokenError != null,
            textStyle = MaterialTheme.typography.bodyLarge,
            textObfuscationMode = if (state.tokenVisible) {
                TextObfuscationMode.Visible
            } else {
                TextObfuscationMode.RevealLastTyped
            },
            trailingIcon = {
                IconButton(
                    onClick = onToggleTokenVisible,
                    modifier = Modifier
                        .size(MinTouchTarget)
                        .highVisibilityFocus(cornerRadius = 28.dp)
                ) {
                    Icon(
                        if (state.tokenVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        contentDescription = stringResource(
                            if (state.tokenVisible) R.string.settings_token_hide else R.string.settings_token_show
                        )
                    )
                }
            },
            colors = fieldColors(),
            modifier = Modifier
                .fillMaxWidth()
                .highVisibilityFocus(cornerRadius = 4.dp)
                .semantics { if (tokenError != null) error(tokenError) }
        )

        // The whole row is one switch for TalkBack and one big touch target.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = MinTouchTarget)
                .highVisibilityFocus()
                .toggleable(
                    value = state.allowInsecureHttp,
                    role = Role.Switch,
                    onValueChange = onAllowInsecureHttpChange
                )
                .padding(vertical = 8.dp)
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_allow_http_label), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.settings_allow_http_detail),
                    style = MaterialTheme.typography.bodyMedium,
                    color = VentureColors.OnSurfaceVariant
                )
            }
            Switch(
                checked = state.allowInsecureHttp,
                onCheckedChange = null,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = VentureColors.OnPrimary,
                    checkedTrackColor = VentureColors.Primary,
                    uncheckedThumbColor = VentureColors.OnSurfaceVariant,
                    uncheckedTrackColor = VentureColors.SurfaceRaised,
                    uncheckedBorderColor = VentureColors.Outline
                )
            )
        }

        if (state.isHttp && state.allowInsecureHttp) {
            StatusCard(
                label = stringResource(R.string.settings_http_warning_label),
                value = stringResource(R.string.settings_http_warning),
                icon = Icons.Outlined.LockOpen,
                tone = StatusTone.Warning
            )
        }

        BigButton(stringResource(R.string.settings_save), onSave, icon = Icons.Outlined.Save)
        BigButton(stringResource(R.string.settings_test), onTest, icon = Icons.Outlined.NetworkCheck)

        StatusLine(state.status)
        BodyText(stringResource(R.string.settings_token_howto))
        extra()
    }
}

@Composable
private fun StatusLine(status: ActionStatus) {
    val label = stringResource(R.string.settings_status_label)
    when (status) {
        ActionStatus.Idle -> Unit

        ActionStatus.Working ->
            StatusCard(
                label,
                stringResource(R.string.settings_status_working),
                Icons.Outlined.HourglassTop,
                StatusTone.Neutral
            )

        ActionStatus.Saved ->
            StatusCard(
                label,
                stringResource(R.string.settings_status_saved),
                Icons.Outlined.CheckCircle,
                StatusTone.Good
            )

        is ActionStatus.Tested -> {
            val (message, good) = apiCheckMessage(status.result)
            StatusCard(
                label = label,
                value = message,
                icon = if (good) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                tone = if (good) StatusTone.Good else StatusTone.Error
            )
        }
    }
}

@Composable
private fun apiCheckMessage(result: ApiCheck): Pair<String, Boolean> = when (result) {
    ApiCheck.Ok -> stringResource(R.string.settings_test_ok) to true
    ApiCheck.Unauthorized -> stringResource(R.string.settings_test_unauthorized) to false
    is ApiCheck.NotHomeAssistant -> stringResource(R.string.settings_test_not_ha) to false
    is ApiCheck.HttpError -> stringResource(R.string.settings_test_http_error, result.httpCode) to false
    ApiCheck.Timeout -> stringResource(R.string.settings_test_timeout) to false
    is ApiCheck.Unreachable -> stringResource(R.string.settings_test_unreachable) to false
}

private fun urlProblemMessage(problem: UrlProblem?): Int = when (problem) {
    UrlProblem.Empty, null -> R.string.settings_error_url_empty
    UrlProblem.MissingScheme -> R.string.settings_error_url_scheme_missing
    UrlProblem.UnsupportedScheme -> R.string.settings_error_url_scheme_unsupported
    UrlProblem.MissingHost -> R.string.settings_error_url_host
    UrlProblem.HasQueryOrFragment -> R.string.settings_error_url_query
    UrlProblem.Malformed -> R.string.settings_error_url_malformed
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = VentureColors.Focus,
    unfocusedBorderColor = VentureColors.Outline,
    focusedLabelColor = VentureColors.Focus,
    unfocusedLabelColor = VentureColors.OnSurfaceVariant,
    errorBorderColor = VentureColors.Error,
    errorLabelColor = VentureColors.Error,
    errorSupportingTextColor = VentureColors.Error,
    focusedSupportingTextColor = VentureColors.OnSurfaceVariant,
    unfocusedSupportingTextColor = VentureColors.OnSurfaceVariant,
    focusedPlaceholderColor = VentureColors.OnSurfaceVariant,
    unfocusedPlaceholderColor = VentureColors.OnSurfaceVariant,
    cursorColor = VentureColors.Focus
)
