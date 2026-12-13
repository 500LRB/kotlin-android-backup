package local.androidbackup.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import local.androidbackup.core.*

@Composable
internal fun Settings(s: ScreenState, send: (Action) -> Unit, browse: () -> String?, transferBusy: Boolean) {
    var path by remember(s.prefs.adbPath) { mutableStateOf(s.prefs.adbPath) }
    val uriHandler = LocalUriHandler.current
    var showUrl by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Panel {
            Heading("ADB executable")
            Detail(s.discoveryError ?: s.installation?.let { "Validated ${it.version}  •  ${it.path}" } ?: "Searching for ADB…")
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(path, { path = it }, Modifier.weight(1f), singleLine = true, label = { Text("Custom executable path") },
                    placeholder = { Text("Automatic discovery") })
                OutlinedButton({ browse()?.let { path = it } }) { Text("Browse…") }
            }
            Detail("Leave the path empty to search PATH, Android SDK folders and app-managed Platform Tools.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ send(Action.Configure(path)) }, enabled = !s.searching) { Text("Validate ADB") }
                TextButton({ try { uriHandler.openUri(Product.toolsPage) } catch (_: Exception) { showUrl = true } }) {
                    Text("Official Platform Tools")
                }
            }
            val progress = s.toolsProgress
            if (progress == null) {
                Detail("Download Google Platform Tools 37.0.3 and use its ADB in the app-managed folder. Review the SDK terms on the official page before accepting.")
                OutlinedButton({ send(Action.InstallTools) }, enabled = !transferBusy && !s.searching && !s.wirelessBusy && !s.rebooting) {
                    Text("Accept SDK terms and install managed ADB")
                }
            } else {
                Detail("${progress.phase} • ${formatSize(progress.bytes.toLong())}")
                if (progress.total > 0) LinearProgressIndicator(progress = { progress.bytes.toFloat() / progress.total })
                else LinearProgressIndicator()
                TextButton({ send(Action.CancelInstall) }) { Text("Cancel installation") }
            }
            if (showUrl) SelectionContainer { Detail(Product.toolsPage) }
        }
        Panel {
            Heading("Appearance")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Theme.entries.forEach { theme ->
                    FilterChip(s.prefs.theme == theme, { send(Action.SetTheme(theme)) }, { Text(theme.name) })
                }
            }
        }
        Panel {
            Heading("Provider preferences")
            Toggle("Attempt without root by default", s.prefs.attemptWithoutRoot) { send(Action.DefaultFallback(it)) }
            Detail("Applies when a device is selected. Each feature can use only its implemented providers.")
        }
        Panel {
            Heading("Backup settings")
            SelectionToggle("Allow large backups", "Allow large backups",
                s.prefs.allowLargeBackups, !transferBusy && !s.rebooting) { send(Action.AllowLargeBackups(it)) }
            Detail("Raises folder listing and manifest limits for large selections. SHA-256 checks still apply.")
            SelectionToggle("Fast backup", "Fast backup",
                s.prefs.fastBackup, !transferBusy && !s.rebooting) { send(Action.FastBackup(it)) }
            Detail("Uses size and modification time for the final recheck of eligible personal files. Same-size changes with the same timestamp can go undetected. APKs retain the full recheck.")
        }
        Panel {
            Heading("Backup exclusions")
            var patterns by remember(s.prefs.exclusions) { mutableStateOf(s.prefs.exclusions.joinToString("\n")) }
            Detail("One case-sensitive file or folder name per line. * matches any characters and ? matches one. Saving resets the backup selection.")
            OutlinedTextField(patterns, { patterns = it }, Modifier.fillMaxWidth(), maxLines = 4,
                label = { Text("Excluded names, for example *.tmp") })
            TextButton({ send(Action.Exclude(patterns.lines().map { it.trim() }.filter(String::isNotEmpty))) },
                enabled = !transferBusy) { Text("Save exclusions") }
        }
        Panel {
            Heading("Saved device profiles")
            Detail("Last known information only. Shared previews are independent of profiles. Clearing removes saved previews, including older per-device copies. Backups and the active session are unchanged.")
            TextButton({ send(Action.ClearPreviews) }, enabled = !transferBusy) { Text("Clear shared previews") }
            if (s.savedDevices.isEmpty()) Detail("No saved devices.")
            s.savedDevices.forEach { device ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(device.description)
                        Detail("Last known • ${device.seen} • ${device.key.take(8)}")
                    }
                    TextButton({ send(Action.ForgetDevice(device.key)) }, enabled = !transferBusy) {
                        Text("Remove profile")
                    }
                }
            }
        }
        Panel {
            Heading("Advanced compatibility")
            SelectionToggle("Experimental legacy Android support", "Experimental legacy Android support",
                s.prefs.experimentalLegacy, !transferBusy && !s.rebooting) { send(Action.ExperimentalLegacy(it)) }
            Detail("For Android 6.0 and earlier. Uses legacy metadata and profile queries when needed. Backup and restore before Android 6 are experimental, untested on many devices and may fail.")
        }
    }
}

@Composable
internal fun DeviceList(s: ScreenState, send: (Action) -> Unit) {
    val inventory = s.inventory
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ send(Action.Refresh) }, enabled = !s.readingDevices && !s.searching) { Text("Refresh") }
            TextButton({ send(Action.Navigate(Page.WIRELESS)) }) { Text("Connect wirelessly") }
            if (s.readingDevices) Detail("Refreshing…")
        }
        if (s.selected != null && s.stage == Stage.DEVICE) {
            Panel {
                Heading("Inspect selected device")
                Toggle("Check existing root with the device’s root manager", s.consent) { send(Action.RootConsent(it)) }
                Detail("Optional read-only identity check. The device may display an approval prompt.")
            }
        }
        if (inventory != null && inventory.malformedRows > 0) Notice("${inventory.malformedRows} unrecognized ADB row(s).")
        when {
            s.discoveryError != null -> Notice(s.discoveryError)
            s.listError != null -> Notice(s.listError)
            inventory == null -> Detail("Waiting for ADB device inventory…")
            inventory.devices.isEmpty() && inventory.malformedRows > 0 -> Detail("Could not identify any device in the response.")
            inventory.devices.isEmpty() -> Panel {
                Heading("No connected devices")
                Detail("Connect a device with USB debugging enabled and approve its debugging dialog. On Windows, check the OEM USB driver.")
            }
            else -> {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(inventory.devices) { device ->
                        val target = inventory.target(device)
                        val selected = target != null && s.selected == target
                        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(8.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                            Row(Modifier.selectable(selected, enabled = target != null, role = Role.RadioButton) { send(Action.Choose(device)) }
                                .padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Heading(device.model ?: device.serial)
                                    Detail("${device.serial}  •  ${device.connection.label}")
                                    Detail(if (device.mode == DeviceMode.AUTHORIZED && target == null)
                                        "A unique ADB transport ID is required. Reconnect and refresh." else device.mode.guidance)
                                }
                                Text(device.mode.label, style = MaterialTheme.typography.labelMedium)
                                RadioButton(selected, onClick = null, enabled = target != null, modifier = Modifier.padding(start = 10.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun Wireless(s: ScreenState, send: (Action) -> Unit, transferBusy: Boolean = false) {
    var pairAddress by remember { mutableStateOf("") }
    var connectAddress by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    val enabled = s.installation != null && !s.wirelessBusy && !transferBusy && s.toolsProgress == null
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Detail("On Android 11 or later, open Wireless debugging in Developer options on a trusted network.")
        if (s.installation == null) Notice("Validate ADB in Settings to use wireless debugging.")
        if (s.wirelessBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
        s.wirelessMessage?.let { Notice(it) }
        Panel {
            Heading("Pair a device")
            Detail("Choose “Pair device with pairing code” on the device. Use the address and code from that dialog.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(pairAddress, { pairAddress = it }, Modifier.weight(1f), label = { Text("IP and pairing port") }, singleLine = true)
                OutlinedTextField(code, { if (it.length <= 6 && it.all { c -> c in '0'..'9' }) code = it }, Modifier.width(130.dp),
                    label = { Text("Pairing code") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                Button({ send(Action.Pair(pairAddress, code)); code = "" }, enabled = enabled && code.length == 6 && pairAddress.isNotBlank()) { Text("Pair") }
            }
        }
        Panel {
            Heading("Connect a device")
            Detail("Use the IP and connection port on the main Wireless debugging screen.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(connectAddress, { connectAddress = it }, Modifier.weight(1f), label = { Text("IP and connection port") }, singleLine = true)
                Button({ send(Action.Connect(connectAddress)) }, enabled = enabled && connectAddress.isNotBlank()) { Text("Connect") }
            }
        }
        Panel {
            Heading("Saved connection endpoints")
            Detail("Only connection addresses are saved locally. Select an address, then choose Connect.")
            TextButton({ send(Action.SaveEndpoint(connectAddress)) }, enabled = connectAddress.isNotBlank()) { Text("Save connection address") }
            s.prefs.endpoints.forEach { endpoint ->
                Row {
                    TextButton({ connectAddress = endpoint }) { Text(endpoint) }
                    TextButton({ send(Action.ForgetEndpoint(endpoint)) }) { Text("Forget") }
                }
            }
        }
        Panel {
            Heading("Legacy USB-assisted TCP/IP")
            val target = s.selected
            val usb = target != null && s.info?.target == target &&
                s.inventory?.devices?.any { it.connection == Connection.USB && s.inventory.target(it) == target } == true
            var trusted by remember(target, usb) { mutableStateOf(false) }
            if (!usb) Detail("Select and inspect an authorized USB connection first.")
            else {
                Notice("Restarts ADB on ${target.serial} and exposes port 5555 to the network without modern TLS pairing. Use only a trusted private network. Return to USB mode or disable debugging when finished.")
                Toggle("I trust this network and approve TCP/IP debugging", trusted) { trusted = it }
                Button({
                    trusted = false
                    send(Action.EnableTcp(requireNotNull(target)))
                }, enabled = enabled && trusted && !transferBusy && !s.rebooting && s.stage == null) {
                    Text("Enable TCP/IP on selected USB device")
                }
                Detail("After restart, enter the device IP and port 5555 above. Inspect the new connection.")
            }
        }
        Panel {
            Heading("Advertised services")
            OutlinedButton({ send(Action.Mdns) }, enabled = enabled) { Text("Discover with mDNS") }
            s.services.forEach { SelectionContainer { Detail(it) } }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
internal fun Information(s: ScreenState, send: (Action) -> Unit) {
    val report = s.info
    val clipboard = LocalClipboardManager.current
    if (report == null) {
        Panel {
            Heading(s.progress?.phase ?: "Inspection required")
            Detail(s.selected?.serial ?: "Choose an authorized device to begin.")
            if (s.progress == null) TextButton({ send(Action.Navigate(Page.DEVICES)) }) { Text("Connected devices") }
        }
        return
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Panel {
                Heading(report.fields["Model"] ?: "Selected Android device")
                Detail("${report.target.serial}  •  Authorized")
                Detail("Root  •  ${report.root.label}")
                Detail("Companion  •  Not evaluated")
                Detail("Packages in current user  •  ${report.packageCount ?: "Unknown"}")
                TextButton({ clipboard.setText(AnnotatedString(report.report())) }) { Text("Copy report without connection ID") }
            }
        }
        item {
            Panel {
                Heading("Device details")
                report.fields.forEach { (key, value) ->
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(key, Modifier.width(150.dp), style = MaterialTheme.typography.bodyMedium)
                        SelectionContainer { Detail(value ?: "Unknown") }
                    }
                }
                report.warnings.forEach { Detail(it) }
            }
        }
        item { Heading("Provider capabilities") }
        items(report.capabilities(s.nonRoot)) { feature ->
            Panel {
                Heading(feature.name)
                if (feature.name == "Private app data") Toggle("Attempt without root", s.nonRoot) { send(Action.FeatureFallback(it)) }
                CapabilityLine("Backup", feature.backup)
                CapabilityLine("Restore", feature.restore)
            }
        }
    }
}

@Composable
private fun CapabilityLine(direction: String, capability: Capability) {
    CapabilityBadge(capability, direction)
    Detail(capability.reason)
}

@Composable
internal fun CapabilityBadge(capability: Capability, direction: String? = null) {
    val color = when (capability.method) {
        Access.ADB -> Color(0xff299664)
        Access.COMPANION -> Color(0xffc08612)
        Access.ROOT -> Color(0xffc64a4a)
        Access.UNKNOWN -> Color.Gray
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(9.dp)) { drawCircle(color) }
        Text(listOfNotNull(direction, capability.method.label).joinToString("  •  "),
            style = MaterialTheme.typography.labelMedium)
        if (capability.availability != Availability.AVAILABLE && capability.method != Access.UNKNOWN) {
            Canvas(Modifier.size(6.dp)) { drawCircle(Color.Gray) }
        }
        Text(capability.availability.label, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun Toggle(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.toggleable(checked, role = Role.Checkbox, onValueChange = change).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}
