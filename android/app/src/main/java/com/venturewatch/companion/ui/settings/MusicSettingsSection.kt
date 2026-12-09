package com.venturewatch.companion.ui.settings

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.venturewatch.companion.R
import com.venturewatch.companion.media.MediaListenerService
import com.venturewatch.companion.ui.components.BigButton
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.theme.VentureColors

/**
 * Settings → Music on the watch: notification access, which Android requires before an app may
 * see what is playing. [onResume] checks it again when the user comes back from system settings.
 */
@Composable
fun MusicSettingsSection(access: Boolean, onResume: () -> Unit) {
    LifecycleResumeEffect(Unit) {
        onResume()
        onPauseOrDispose { }
    }
    val context = LocalContext.current
    Text(
        stringResource(R.string.settings_section_music),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.semantics { heading() }
    )
    BodyText(stringResource(R.string.settings_music_detail))
    Text(
        stringResource(if (access) R.string.settings_music_allowed else R.string.settings_music_not_allowed),
        style = MaterialTheme.typography.titleMedium,
        color = if (access) VentureColors.Primary else VentureColors.OnSurfaceVariant
    )
    BigButton(
        text = stringResource(if (access) R.string.settings_music_change else R.string.settings_music_allow),
        onClick = { openNotificationAccess(context) }
    )
}

private fun openNotificationAccess(context: Context) {
    val component = ComponentName(context, MediaListenerService::class.java)
    val detail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString())
    } else {
        null
    }
    for (intent in listOfNotNull(detail, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: ActivityNotFoundException) {
            // Some phones lack the detail page: try the list.
        }
    }
}
