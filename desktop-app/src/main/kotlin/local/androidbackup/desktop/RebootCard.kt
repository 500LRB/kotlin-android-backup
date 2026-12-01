package local.androidbackup.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import local.androidbackup.device.RebootMode
import local.androidbackup.device.unavailableReason

@Composable
internal fun RebootCard(s: ScreenState, send: (Action) -> Unit, transferBusy: Boolean) {
    val target = s.selected
    var menu by remember(target) { mutableStateOf(false) }
    var pending by remember(target) { mutableStateOf<RebootMode?>(null) }
    val available = target != null && s.canReboot(target, RebootMode.SYSTEM) && !transferBusy
    Panel {
        Heading("Reboot device")
        Detail(
            when {
                s.rebooting -> "Sending reboot request…"
                transferBusy || s.wirelessBusy || s.stage != null ->
                    "Available after the active operation finishes."
                !available -> "Select and inspect an authorized device."
                else -> "Choose a mode for ${target.serial}. Mode support varies by device."
            }
        )
        Box {
            OutlinedButton({ menu = true }, enabled = available) { Text("Choose reboot mode") }
            DropdownMenu(expanded = menu && available, onDismissRequest = { menu = false }) {
                RebootMode.entries.forEach { mode ->
                    val reason = s.info?.let { mode.unavailableReason(it) }
                    DropdownMenuItem(
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(mode.label)
                                reason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            }
                        },
                        onClick = {
                            menu = false
                            pending = mode
                        },
                        enabled = reason == null,
                    )
                }
            }
        }
    }
    val mode = pending
    if (target != null && mode != null) {
        val canConfirm = available && s.canReboot(target, mode)
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Reboot to ${mode.label}?") },
            text = {
                Text(
                    "Device ${target.serial} will disconnect from ADB. Save any work on the device before continuing."
                )
            },
            dismissButton = { TextButton({ pending = null }) { Text("Cancel") } },
            confirmButton = {
                Button(
                    {
                        pending = null
                        send(Action.Reboot(target, mode))
                    },
                    enabled = canConfirm,
                ) {
                    Text("Reboot")
                }
            },
        )
    }
}
