package com.venturewatch.companion.ui.log

import android.content.Intent
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.venturewatch.companion.AppContainer
import com.venturewatch.companion.BuildConfig
import com.venturewatch.companion.R
import com.venturewatch.companion.diag.LogFormat
import java.net.URI
import kotlinx.coroutines.launch

@Composable
fun LogRoute(container: AppContainer) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val entries by container.eventLog.entries.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf(LogFilter.All) }
    var hideHost by rememberSaveable { mutableStateOf(true) }

    LogScreen(
        state = LogUiState(entries, filter, hideHost),
        actions = LogActions(
            onFilter = { filter = it },
            onHideHostChange = { hideHost = it },
            onShare = {
                scope.launch {
                    val host = if (hideHost) hostOf(container.settingsRepository.current().baseUrl) else null
                    val header = resources.getString(
                        R.string.log_share_header,
                        BuildConfig.VERSION_NAME,
                        Build.VERSION.RELEASE,
                        entries.size
                    )
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, resources.getString(R.string.log_share_subject))
                        putExtra(Intent.EXTRA_TEXT, LogFormat.shareText(entries, header, host))
                    }
                    context.startActivity(Intent.createChooser(send, resources.getString(R.string.log_share)))
                }
            },
            onClear = { container.eventLog.clear() }
        )
    )
}

/** The host part of the saved HA address, or null if there is none. */
internal fun hostOf(baseUrl: String): String? =
    runCatching { URI(baseUrl.trim()).host }.getOrNull()?.takeIf { it.isNotBlank() }
