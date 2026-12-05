@file:OptIn(ExperimentalMaterial3Api::class)

package com.tailconnector.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.tailconnector.app.data.AppSettings
import com.tailconnector.app.data.DaemonConfigDto
import com.tailconnector.app.data.DaemonModuleState
import com.tailconnector.app.data.DaemonStatusResponse
import com.tailconnector.app.ui.components.ContentMaxWidth
import com.tailconnector.app.ui.components.GroupCard
import com.tailconnector.app.ui.components.InsetDivider
import com.tailconnector.app.ui.components.StatusDot
import com.tailconnector.app.ui.components.SwitchRow
import com.tailconnector.app.ui.components.contentInset
import com.tailconnector.app.ui.theme.statusColors
import java.util.Locale

@Composable
fun SettingsScreen(
    nativeMode: Boolean,
    daemonConfig: DaemonConfigDto?,
    appSettings: AppSettings,
    moduleState: DaemonModuleState?,
    daemonStatus: DaemonStatusResponse?,
    batteryExempt: Boolean,
    daemonBusy: Boolean,
    onBack: () -> Unit,
    onSaveApp: (AppSettings) -> Unit,
    onSaveDaemon: (DaemonConfigDto) -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onControlDaemon: (String) -> Unit,
    onInstallModule: () -> Unit,
    onUninstallModule: () -> Unit
) {
    // In native mode the daemon's config is the source of truth; otherwise the app's own settings.
    val cfg = if (nativeMode) daemonConfig else null
    val savedPort = cfg?.port ?: appSettings.port
    val savedToken = cfg?.token ?: appSettings.token
    val savedSocket = cfg?.tailscaleSocket ?: appSettings.customSocketPath
    val savedSensitive = cfg?.respectSensitive ?: appSettings.respectSensitive

    var portText by rememberSaveable { mutableStateOf(savedPort.toString()) }
    var tokenText by rememberSaveable { mutableStateOf(savedToken) }
    var socketText by rememberSaveable { mutableStateOf(savedSocket) }
    var skipSensitive by rememberSaveable { mutableStateOf(savedSensitive) }
    var startOnBoot by rememberSaveable { mutableStateOf(appSettings.startOnBoot) }
    var showToken by rememberSaveable { mutableStateOf(false) }
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    var confirmUninstall by rememberSaveable { mutableStateOf(false) }

    val port = portText.toIntOrNull()
    val portValid = port != null && port in 1024..65535
    val portChanged = portText != savedPort.toString()

    // The callbacks below read the draft from its state holders when invoked instead of closing
    // over the derived values above: Compose may hand a stale function reference to BackHandler,
    // so a captured `dirty` or `port` could no longer match what the user sees.
    fun draftIsDirty(): Boolean = portText != savedPort.toString() ||
        tokenText.trim() != savedToken ||
        socketText.trim() != savedSocket ||
        skipSensitive != savedSensitive ||
        (!nativeMode && startOnBoot != appSettings.startOnBoot)

    val dirty = draftIsDirty()
    val daemonUnavailable = nativeMode && cfg == null
    val canSave = dirty && portValid && !daemonUnavailable

    fun save() {
        val validPort = portText.toIntOrNull()?.takeIf { it in 1024..65535 } ?: return
        if (!draftIsDirty() || (nativeMode && cfg == null)) return
        if (cfg != null) {
            onSaveDaemon(
                cfg.copy(
                    port = validPort,
                    token = tokenText.trim(),
                    tailscaleSocket = socketText.trim(),
                    respectSensitive = skipSensitive
                )
            )
        } else {
            onSaveApp(
                appSettings.copy(
                    port = validPort,
                    token = tokenText.trim(),
                    customSocketPath = socketText.trim(),
                    respectSensitive = skipSensitive,
                    startOnBoot = startOnBoot
                )
            )
        }
    }

    fun requestBack() {
        if (draftIsDirty()) confirmDiscard = true else onBack()
    }

    BackHandler(onBack = ::requestBack)
    // The form is a centred column; line the bars up with it on wide screens.
    val inset = contentInset()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = ::requestBack, modifier = Modifier.padding(start = inset)) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        },
        bottomBar = {
            // Rides above the keyboard so Save stays reachable while typing.
            Surface(
                modifier = Modifier.imePadding(),
                color = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Column(
                    modifier = Modifier.padding(
                        start = 16.dp + inset,
                        end = 16.dp + inset,
                        top = 12.dp,
                        bottom = 12.dp
                    )
                ) {
                    if (dirty && daemonUnavailable) {
                        Text(
                            text = "Start the native daemon to edit its settings.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = ::requestBack, modifier = Modifier.weight(1f)) {
                            Text("Cancel")
                        }
                        Button(onClick = ::save, enabled = canSave, modifier = Modifier.weight(1f)) {
                            Text("Save changes", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = ContentMaxWidth)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp)
            ) {
                SettingsSection(title = "Sync") {
                    val portInvalid = portChanged && !portValid
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                        label = { Text("Sync port") },
                        supportingText = {
                            Text(if (portInvalid) "Port must be between 1024 and 65535." else "Must match your other devices.")
                        },
                        isError = portInvalid,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Next
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = tokenText,
                        onValueChange = { tokenText = it },
                        label = { Text("Bearer token") },
                        supportingText = { Text("Optional. Must match your other devices.") },
                        singleLine = true,
                        visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Next
                        ),
                        trailingIcon = {
                            IconButton(onClick = { showToken = !showToken }) {
                                Icon(
                                    imageVector = if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (showToken) "Hide token" else "Show token"
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                SettingsSection(title = "Behaviour") {
                    GroupCard {
                        SwitchRow(
                            title = "Skip sensitive clips",
                            supporting = "Ignore content marked as sensitive, such as passwords.",
                            checked = skipSensitive,
                            onCheckedChange = { skipSensitive = it }
                        )
                        if (!nativeMode) {
                            InsetDivider()
                            SwitchRow(
                                title = "Start on boot",
                                supporting = "Start the sync service when the device starts.",
                                checked = startOnBoot,
                                onCheckedChange = { startOnBoot = it }
                            )
                            InsetDivider()
                            BatteryRow(exempt = batteryExempt, onClick = onRequestBatteryExemption)
                        }
                    }
                }

                SettingsSection(title = "Connection") {
                    OutlinedTextField(
                        value = socketText,
                        onValueChange = { socketText = it },
                        label = { Text("tailscaled.sock path") },
                        supportingText = { Text("Optional. Leave empty to detect it automatically.") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Ascii,
                            imeAction = ImeAction.Done
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (nativeMode && moduleState != null) {
                    SettingsSection(title = "Native daemon") {
                        DaemonCard(
                            module = moduleState,
                            daemonStatus = daemonStatus,
                            busy = daemonBusy,
                            onControl = onControlDaemon,
                            onInstall = onInstallModule,
                            onUninstall = { confirmUninstall = true }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard changes?") },
            text = { Text("Your edits to the settings will be lost.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    onBack()
                }) { Text("Discard") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") }
            }
        )
    }
    if (confirmUninstall) {
        AlertDialog(
            onDismissRequest = { confirmUninstall = false },
            title = { Text("Uninstall the module?") },
            text = { Text("Clipboard sync will fall back to the app service after the next reboot.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmUninstall = false
                        onUninstallModule()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("Uninstall") }
            },
            dismissButton = {
                TextButton(onClick = { confirmUninstall = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = title.uppercase(Locale.getDefault()),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary
        )
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content
        )
    }
}

@Composable
private fun BatteryRow(exempt: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Battery optimization", style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(2.dp))
            Text(
                text = if (exempt) {
                    "Unrestricted · the sync service may run in the background"
                } else {
                    "Restricted · Android may stop the sync service"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(16.dp))
        if (!exempt) {
            Text(
                text = "Allow",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun DaemonCard(
    module: DaemonModuleState,
    daemonStatus: DaemonStatusResponse?,
    busy: Boolean,
    onControl: (String) -> Unit,
    onInstall: () -> Unit,
    onUninstall: () -> Unit
) {
    val status = MaterialTheme.statusColors
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val meta = listOfNotNull(
        module.moduleVersion.ifBlank { null }?.let { "Module $it" },
        daemonStatus?.version?.takeIf { it.isNotBlank() }?.let { "Daemon $it" },
        if (module.running && module.pid > 0) "PID ${module.pid}" else null
    )
    GroupCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusDot(if (module.running) status.ok else status.bad, size = 10.dp)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (module.running) "Running" else "Stopped",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold
                )
                if (meta.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = meta.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = onSurfaceVariant
                    )
                }
            }
        }
        if (busy) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            )
        }
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (module.running) {
                DaemonAction(Icons.Rounded.RestartAlt, "Restart", enabled = !busy, tonal = true) { onControl("restart") }
                DaemonAction(Icons.Rounded.Stop, "Stop", enabled = !busy) { onControl("stop") }
            } else {
                DaemonAction(Icons.Rounded.PlayArrow, "Start daemon", enabled = !busy, filled = true) { onControl("start") }
            }
        }
        InsetDivider()
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onInstall, enabled = !busy) {
                DaemonActionContent(Icons.Rounded.SystemUpdate, "Update module")
            }
            Spacer(Modifier.weight(1f))
            TextButton(
                onClick = onUninstall,
                enabled = !busy,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
            ) {
                DaemonActionContent(Icons.Rounded.DeleteOutline, "Uninstall")
            }
        }
    }
}

@Composable
private fun DaemonAction(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    tonal: Boolean = false,
    filled: Boolean = false,
    onClick: () -> Unit
) {
    when {
        filled -> Button(onClick = onClick, enabled = enabled) { DaemonActionContent(icon, label) }
        tonal -> FilledTonalButton(onClick = onClick, enabled = enabled) { DaemonActionContent(icon, label) }
        else -> OutlinedButton(onClick = onClick, enabled = enabled) { DaemonActionContent(icon, label) }
    }
}

@Composable
private fun DaemonActionContent(icon: ImageVector, label: String) {
    Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
    Spacer(Modifier.width(8.dp))
    Text(label)
}
