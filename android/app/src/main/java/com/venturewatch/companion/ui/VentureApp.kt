package com.venturewatch.companion.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.automirrored.outlined.DirectionsWalk
import androidx.compose.material.icons.automirrored.outlined.ListAlt
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Watch
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Watch
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.venturewatch.companion.BuildConfig
import com.venturewatch.companion.R
import com.venturewatch.companion.VentureApplication
import com.venturewatch.companion.brightness.BrightnessSetting
import com.venturewatch.companion.brightness.WatchBrightnessMath
import com.venturewatch.companion.data.WatchScreenSettings
import com.venturewatch.companion.notify.NotifyStore
import com.venturewatch.companion.steps.StepsReport
import com.venturewatch.companion.ui.components.BigButton
import com.venturewatch.companion.ui.components.highVisibilityFocus
import com.venturewatch.companion.ui.home.HomeRoute
import com.venturewatch.companion.ui.lights.LightsScreen
import com.venturewatch.companion.ui.lights.LightsViewModel
import com.venturewatch.companion.ui.log.LogRoute
import com.venturewatch.companion.ui.settings.BrightnessSettingsSection
import com.venturewatch.companion.ui.settings.LockSettingsSection
import com.venturewatch.companion.ui.settings.MusicSettingsSection
import com.venturewatch.companion.ui.settings.NotificationSettingsSection
import com.venturewatch.companion.ui.settings.SettingsScreen
import com.venturewatch.companion.ui.settings.SettingsViewModel
import com.venturewatch.companion.ui.settings.StepsSettingsSection
import com.venturewatch.companion.ui.settings.TvChoice
import com.venturewatch.companion.ui.settings.TvSettingsSection
import com.venturewatch.companion.ui.settings.WatchScreenSection
import com.venturewatch.companion.ui.settings.WeatherChoice
import com.venturewatch.companion.ui.settings.WeatherSettingsSection
import com.venturewatch.companion.ui.steps.StepsDayRoute
import com.venturewatch.companion.ui.steps.StepsRoute
import com.venturewatch.companion.ui.theme.MinTouchTarget
import com.venturewatch.companion.ui.theme.VentureColors
import com.venturewatch.companion.ui.watch.VirtualWatchActions
import com.venturewatch.companion.ui.watch.VirtualWatchContent
import com.venturewatch.companion.ui.watch.WatchRoute
import com.venturewatch.ha.HaConnectionState
import java.time.LocalDate
import kotlinx.coroutines.launch

enum class Destination(
    val route: String,
    @StringRes val label: Int,
    val icon: ImageVector,
    val selectedIcon: ImageVector
) {
    Home("home", R.string.nav_home, Icons.Outlined.Home, Icons.Filled.Home),
    Steps(
        "steps",
        R.string.nav_steps,
        Icons.AutoMirrored.Outlined.DirectionsWalk,
        Icons.AutoMirrored.Filled.DirectionsWalk
    ),
    Lights("lights", R.string.nav_lights, Icons.Outlined.Lightbulb, Icons.Filled.Lightbulb),
    Watch("watch", R.string.nav_watch, Icons.Outlined.Watch, Icons.Filled.Watch),
    Log("log", R.string.nav_log, Icons.AutoMirrored.Outlined.ListAlt, Icons.AutoMirrored.Filled.ListAlt),
    Settings("settings", R.string.nav_settings, Icons.Outlined.Settings, Icons.Filled.Settings)
}

/**
 * Above this font scale five bottom-bar labels no longer fit, so navigation
 * switches to one full-width Menu button that opens a list of large buttons.
 */
const val LARGE_TEXT_FONT_SCALE = 1.3f

/** One day's steps by hour, opened from the Steps tab. */
const val STEPS_DAY_ROUTE = "steps/{date}"

/** Debug-only screen, opened from the Watch tab (not in the bottom bar). */
const val VIRTUAL_WATCH_ROUTE = "virtual_watch"

@Composable
fun VentureApp(navController: NavHostController = rememberNavController()) {
    val backStack by navController.currentBackStackEntryAsState()
    val route = backStack?.destination?.route
    val current = if (route == VIRTUAL_WATCH_ROUTE) {
        Destination.Watch
    } else if (route == STEPS_DAY_ROUTE) {
        Destination.Steps
    } else {
        Destination.entries.firstOrNull { it.route == route } ?: Destination.Home
    }
    val largeText = LocalDensity.current.fontScale > LARGE_TEXT_FONT_SCALE

    fun go(dest: Destination) {
        navController.navigate(dest.route) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (largeText) {
                LargeTextNavigation(current = current, onSelect = ::go)
            } else {
                BottomNavigation(current = current, onSelect = ::go)
            }
        }
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = Destination.Home.route,
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
        ) {
            composable(Destination.Home.route) {
                val container = (LocalContext.current.applicationContext as VentureApplication).container
                HomeRoute(container, onOpenSettings = { go(Destination.Settings) })
            }
            composable(Destination.Steps.route) {
                val container = (LocalContext.current.applicationContext as VentureApplication).container
                StepsRoute(container, onOpenDay = { navController.navigate("steps/$it") })
            }
            composable(STEPS_DAY_ROUTE) { entry ->
                val container = (LocalContext.current.applicationContext as VentureApplication).container
                val date = entry.arguments?.getString("date")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                StepsDayRoute(container, date ?: LocalDate.now())
            }
            composable(Destination.Lights.route) {
                val container = (LocalContext.current.applicationContext as VentureApplication).container
                val vm: LightsViewModel = viewModel {
                    LightsViewModel(
                        container.lightsRepository,
                        container.favoritesRepository,
                        container.haClient.state,
                        container.settingsRepository.settings
                    )
                }
                LightsScreen(vm, onOpenSettings = { go(Destination.Settings) })
            }
            composable(Destination.Watch.route) {
                val container = (LocalContext.current.applicationContext as VentureApplication).container
                WatchRoute(container, onOpenVirtualWatch = { navController.navigate(VIRTUAL_WATCH_ROUTE) })
            }
            if (BuildConfig.DEBUG) {
                composable(VIRTUAL_WATCH_ROUTE) {
                    val container = (LocalContext.current.applicationContext as VentureApplication).container
                    val fake = container.virtualWatch
                    val state by fake.watch.state.collectAsStateWithLifecycle()
                    var selected by rememberSaveable { mutableIntStateOf(0) }
                    val count = state.entities.size.coerceAtLeast(1)
                    VirtualWatchContent(
                        state = state,
                        selectedLight = selected.coerceIn(0, count - 1),
                        actions = VirtualWatchActions(
                            previousLight = { selected = (selected - 1 + count) % count },
                            nextLight = { selected = (selected + 1) % count },
                            toggle = fake.watch::toggle,
                            dimmer = { fake.watch.stepBrightness(it, up = false) },
                            brighter = { fake.watch.stepBrightness(it, up = true) },
                            dismiss = fake.watch::dismissNotification,
                            dropLink = fake::simulateLinkLoss
                        )
                    )
                }
            }
            composable(Destination.Log.route) {
                LogRoute((LocalContext.current.applicationContext as VentureApplication).container)
            }
            composable(Destination.Settings.route) {
                val container = (LocalContext.current.applicationContext as VentureApplication).container
                val vm: SettingsViewModel = viewModel {
                    SettingsViewModel(container.settingsRepository, container.apiChecker)
                }
                SettingsScreen(vm) {
                    val scope = rememberCoroutineScope()
                    val showOnPhone by container.notifyStore.showOnPhone.collectAsStateWithLifecycle(false)
                    val ttl by container.notifyStore.ttlMinutes.collectAsStateWithLifecycle(
                        NotifyStore.DEFAULT_TTL_MINUTES
                    )
                    NotificationSettingsSection(
                        showOnPhone = showOnPhone,
                        ttlMinutes = ttl,
                        onShowOnPhoneChange = { scope.launch { container.notifyStore.setShowOnPhone(it) } },
                        onTtlChange = { scope.launch { container.notifyStore.setTtlMinutes(it) } }
                    )
                    val allowUnlock by container.lockSettings.allowWatchUnlock.collectAsStateWithLifecycle(true)
                    LockSettingsSection(
                        allowWatchUnlock = allowUnlock,
                        onAllowWatchUnlockChange = { scope.launch { container.lockSettings.setAllowWatchUnlock(it) } }
                    )
                    val stepGoal by container.stepsSettings.goal.collectAsStateWithLifecycle(StepsReport.DEFAULT_GOAL)
                    val remindersOn by container.stepsSettings.remindersOn.collectAsStateWithLifecycle(true)
                    val reminderHours by container.stepsSettings.reminderHours.collectAsStateWithLifecycle(
                        StepsReport.DEFAULT_REMINDER_HOURS
                    )
                    StepsSettingsSection(
                        goal = stepGoal,
                        onGoalChange = { scope.launch { container.stepsSettings.setGoal(it) } },
                        remindersOn = remindersOn,
                        onRemindersOnChange = { scope.launch { container.stepsSettings.setRemindersOn(it) } },
                        reminderHours = reminderHours,
                        onToggleHour = { scope.launch { container.stepsSettings.toggleReminderHour(it) } }
                    )
                    val brightness by container.brightnessSettings.setting.collectAsStateWithLifecycle(
                        BrightnessSetting(true, WatchBrightnessMath.DEFAULT_PCT)
                    )
                    val lux by container.ambientLight.last.collectAsStateWithLifecycle()
                    BrightnessSettingsSection(
                        setting = brightness,
                        hasSensor = container.ambientLight.hasSensor,
                        lux = lux,
                        onAutoChange = { scope.launch { container.brightnessSettings.setAuto(it) } },
                        onManual = { scope.launch { container.brightnessSettings.setManual(it) } }
                    )
                    val tvAll by container.tvPlayers.all.collectAsStateWithLifecycle()
                    val tvShown by container.tvPlayers.shown.collectAsStateWithLifecycle(emptyList())
                    val tvRows by container.tvPlayers.groups.collectAsStateWithLifecycle(emptyList())
                    val tvChosen by container.tvSettings.chosen.collectAsStateWithLifecycle(null)
                    val tvHa by container.haClient.state.collectAsStateWithLifecycle()
                    TvSettingsSection(
                        choices = tvAll.values.map { TvChoice(it.entityId, it.displayName, it.state) },
                        shown = tvShown,
                        rows = tvRows.map { it.members },
                        automatic = tvChosen == null,
                        haConnected = tvHa == HaConnectionState.Connected,
                        onToggle = { id -> scope.launch { container.tvSettings.toggle(id, tvShown) } },
                        onAutomatic = { scope.launch { container.tvSettings.reset() } }
                    )
                    val musicAccess by container.mediaBridge.access.collectAsStateWithLifecycle()
                    MusicSettingsSection(access = musicAccess, onResume = container.mediaBridge::refreshAccess)
                    val wakeSeconds by container.watchScreenSettings.wakeSeconds.collectAsStateWithLifecycle(
                        WatchScreenSettings.DEFAULT_WAKE_S
                    )
                    val autoLock by container.watchScreenSettings.autoLockSeconds.collectAsStateWithLifecycle(
                        WatchScreenSettings.DEFAULT_AUTO_LOCK_S
                    )
                    WatchScreenSection(
                        wakeSeconds = wakeSeconds,
                        onWakeSecondsChange = { scope.launch { container.watchScreenSettings.setWakeSeconds(it) } },
                        autoLockSeconds = autoLock,
                        onAutoLockSecondsChange = {
                            scope.launch { container.watchScreenSettings.setAutoLockSeconds(it) }
                        }
                    )
                    val weatherEntity by container.weatherSettings.entityId.collectAsStateWithLifecycle(null)
                    val weatherStates by container.weatherRepository.choices.collectAsStateWithLifecycle()
                    val weatherReport by container.weatherRepository.report.collectAsStateWithLifecycle()
                    val haState by container.haClient.state.collectAsStateWithLifecycle()
                    WeatherSettingsSection(
                        choices = weatherStates.map { WeatherChoice(it.entityId, it.displayName) },
                        selected = weatherEntity,
                        report = weatherReport,
                        haConnected = haState == HaConnectionState.Connected,
                        onSelect = { scope.launch { container.weatherSettings.setEntityId(it) } }
                    )
                }
            }
        }
    }
}

@Composable
private fun BottomNavigation(current: Destination, onSelect: (Destination) -> Unit) {
    NavigationBar(containerColor = VentureColors.Surface) {
        Destination.entries.forEach { dest ->
            val isSelected = dest == current
            NavigationBarItem(
                selected = isSelected,
                onClick = { onSelect(dest) },
                icon = {
                    Icon(
                        if (isSelected) dest.selectedIcon else dest.icon,
                        contentDescription = null,
                        modifier = Modifier.size(28.dp)
                    )
                },
                label = {
                    Text(
                        stringResource(dest.label),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                alwaysShowLabel = true,
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = VentureColors.OnPrimaryContainer,
                    selectedTextColor = VentureColors.Primary,
                    indicatorColor = VentureColors.PrimaryContainer,
                    unselectedIconColor = VentureColors.OnSurfaceVariant,
                    unselectedTextColor = VentureColors.OnSurfaceVariant
                ),
                modifier = Modifier
                    .heightIn(min = MinTouchTarget)
                    .highVisibilityFocus()
            )
        }
    }
}

@Composable
private fun LargeTextNavigation(current: Destination, onSelect: (Destination) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val currentLabel = stringResource(current.label)
    Surface(color = VentureColors.Surface) {
        BigButton(
            text = "${stringResource(R.string.nav_menu)}: $currentLabel",
            onClick = { open = true },
            icon = Icons.Outlined.Menu,
            modifier = Modifier
                .navigationBarsPadding()
                .padding(12.dp)
        )
    }
    if (open) {
        Dialog(onDismissRequest = { open = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(
                color = VentureColors.Background,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp)
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        stringResource(R.string.nav_menu_title),
                        style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.semantics { heading() }
                    )
                    Destination.entries.forEach { dest ->
                        val isCurrent = dest == current
                        val label = stringResource(dest.label)
                        if (isCurrent) {
                            // Current screen: different color AND a check mark AND "(current)" text.
                            FilledTonalButton(
                                onClick = { open = false },
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = VentureColors.PrimaryContainer,
                                    contentColor = VentureColors.OnPrimaryContainer
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = MinTouchTarget)
                                    .highVisibilityFocus(cornerRadius = 28.dp)
                                    .semantics { selected = true }
                            ) {
                                Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(24.dp))
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    stringResource(R.string.nav_menu_current_item, label),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        } else {
                            BigButton(
                                text = label,
                                onClick = {
                                    open = false
                                    onSelect(dest)
                                },
                                icon = dest.icon,
                                modifier = Modifier.semantics { selected = false }
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = { open = false },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = MinTouchTarget)
                            .highVisibilityFocus(cornerRadius = 28.dp)
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = null)
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(R.string.nav_menu_close), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}
