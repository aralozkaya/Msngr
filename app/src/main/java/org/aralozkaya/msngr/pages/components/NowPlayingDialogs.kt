@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.aralozkaya.msngr.pages.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.aralozkaya.msngr.DiscoverableMediaApp
import org.aralozkaya.msngr.NowPlayingController
import org.aralozkaya.msngr.NowPlayingSourceMode
import org.aralozkaya.msngr.R
import org.aralozkaya.msngr.SessionPrefs
import org.aralozkaya.msngr.currentMessengerRepository
import org.aralozkaya.msngr.nowPlayingController

/**
 * Shared dialog for choosing whether "What I'm listening to?" shares from all apps or a
 * specific subset of Android media apps.
 */
@Composable
internal fun NowPlayingSourcePickerDialog(
    initialMode: NowPlayingSourceMode,
    initialSelectedPackages: Set<String>,
    apps: List<DiscoverableMediaApp>,
    showModeSelector: Boolean = true,
    dismissOnClickOutside: Boolean = true,
    stateKey: Any? = Unit,
    title: String = stringResource(R.string.now_playing_picker_title),
    confirmLabel: String = stringResource(R.string.now_playing_picker_save),
    onConfirm: (NowPlayingSourceMode, Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedModeName by rememberSaveable(stateKey) { mutableStateOf(initialMode.name) }
    var selectedPackagesList by rememberSaveable(stateKey) {
        mutableStateOf(initialSelectedPackages.sorted())
    }
    val selectedMode = remember(selectedModeName) {
        NowPlayingSourceMode.entries.firstOrNull { it.name == selectedModeName }
            ?: NowPlayingSourceMode.AllApps
    }
    val selectedPackages = remember(selectedPackagesList) { selectedPackagesList.toSet() }

    fun togglePackage(packageName: String) {
        selectedPackagesList = if (packageName in selectedPackages) {
            selectedPackagesList.filterNot { it == packageName }
        } else {
            (selectedPackagesList + packageName).distinct().sorted()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = dismissOnClickOutside,
        ),
        modifier = Modifier.testTag("now-playing-picker-dialog"),
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (showModeSelector) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        SourceModeOptionRow(
                            selected = selectedMode == NowPlayingSourceMode.AllApps,
                            label = stringResource(R.string.now_playing_mode_all_apps),
                            supporting = stringResource(R.string.now_playing_mode_all_apps_summary),
                            onClick = { selectedModeName = NowPlayingSourceMode.AllApps.name },
                            modifier = Modifier.testTag("now-playing-mode-all"),
                        )
                        SourceModeOptionRow(
                            selected = selectedMode == NowPlayingSourceMode.SelectedAppsOnly,
                            label = stringResource(R.string.now_playing_mode_selected_apps),
                            supporting = stringResource(R.string.now_playing_mode_selected_apps_summary_you_singular),
                            onClick = { selectedModeName = NowPlayingSourceMode.SelectedAppsOnly.name },
                            modifier = Modifier.testTag("now-playing-mode-selected"),
                        )
                    }
                }
                if (selectedMode == NowPlayingSourceMode.SelectedAppsOnly) {
                    if (apps.isEmpty()) {
                        Text(
                            text = stringResource(R.string.now_playing_picker_no_apps_found),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("now-playing-picker-empty-apps"),
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .testTag("now-playing-picker-app-list"),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            items(apps, key = DiscoverableMediaApp::packageName) { app ->
                                val checked = app.packageName in selectedPackages
                                val supporting = when {
                                    app.isActiveSession -> stringResource(R.string.now_playing_app_active_session)
                                    !app.hasResolvedLabel -> stringResource(
                                        R.string.now_playing_app_saved,
                                        app.packageName,
                                    )
                                    app.label != app.packageName -> app.packageName
                                    else -> null
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .toggleable(
                                            value = checked,
                                            role = Role.Checkbox,
                                            onValueChange = { togglePackage(app.packageName) },
                                        )
                                        .padding(vertical = 8.dp, horizontal = 4.dp)
                                        .testTag("now-playing-app-${app.packageName}"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = null,
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = app.label,
                                            style = MaterialTheme.typography.bodyLarge,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (supporting != null) {
                                            Text(
                                                text = supporting,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (app.isActiveSession) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Text(
                        text = stringResource(R.string.now_playing_picker_missing_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("now-playing-picker-missing-hint"),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(selectedMode, selectedPackages) },
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.testTag("now-playing-picker-confirm"),
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("now-playing-picker-cancel"),
            ) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

@Composable
private fun SourceModeOptionRow(
    selected: Boolean,
    label: String,
    supporting: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(vertical = 8.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = supporting,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Displays the mandatory upgrade source-selection prompt on signed-in screens when an existing
 * account had "What I'm listening to?" enabled before per-app filtering was configured.
 */
@Composable
internal fun NowPlayingUpgradePromptHost(
    nowPlayingController: NowPlayingController? = null,
    isAuthenticatedScreen: (() -> Boolean)? = null,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val activeController = nowPlayingController ?: remember(context) { context.nowPlayingController }
    val uiState by activeController.uiState.collectAsState()
    var discoveryRefreshTick by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner, activeController) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                activeController.refreshState()
                discoveryRefreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val authenticated = isAuthenticatedScreen?.invoke() ?: (
        SessionPrefs.canOpenAuthenticatedScreens(context) &&
            context.currentMessengerRepository?.hasSignedInSession == true
        )
    if (!authenticated || !uiState.requiresSourceSetup) {
        return
    }

    val accountKey = uiState.accountKey ?: "active"
    var showingPicker by rememberSaveable(accountKey) { mutableStateOf(false) }

    if (showingPicker) {
        val apps = remember(
            showingPicker,
            discoveryRefreshTick,
            uiState.selectedPackages,
            uiState.activeSessionPackages,
        ) {
            activeController.discoverMediaApps()
        }
        NowPlayingSourcePickerDialog(
            initialMode = NowPlayingSourceMode.SelectedAppsOnly,
            initialSelectedPackages = uiState.selectedPackages,
            apps = apps,
            showModeSelector = false,
            dismissOnClickOutside = false,
            stateKey = "upgrade:$accountKey",
            title = stringResource(R.string.now_playing_upgrade_picker_title),
            confirmLabel = stringResource(R.string.now_playing_picker_save),
            onConfirm = { mode, packages ->
                showingPicker = false
                activeController.confirmSourceAndEnable(mode, packages)
            },
            onDismiss = {
                showingPicker = false
            },
        )
    } else {
        AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(
                dismissOnBackPress = false,
                dismissOnClickOutside = false,
            ),
            modifier = Modifier.testTag("now-playing-upgrade-dialog"),
            title = { Text(stringResource(R.string.now_playing_upgrade_title_you_singular)) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(stringResource(R.string.now_playing_upgrade_body_you_singular))
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                activeController.confirmSourceAndEnable(
                                    NowPlayingSourceMode.AllApps,
                                    emptySet(),
                                )
                            },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("now-playing-upgrade-all-apps"),
                        ) {
                            Text(stringResource(R.string.now_playing_mode_all_apps))
                        }
                        OutlinedButton(
                            onClick = { showingPicker = true },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("now-playing-upgrade-selected-apps"),
                        ) {
                            Text(stringResource(R.string.now_playing_mode_selected_apps))
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = { activeController.setEnabled(false) },
                    modifier = Modifier.testTag("now-playing-upgrade-turn-off"),
                ) {
                    Text(stringResource(R.string.now_playing_upgrade_turn_off))
                }
            },
        )
    }
}
