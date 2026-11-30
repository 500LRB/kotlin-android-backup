package local.androidbackup.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import local.androidbackup.core.Availability
import local.androidbackup.core.DeviceMode

private val light = lightColorScheme(primary = Color(0xff12665c), onPrimary = Color.White,
    primaryContainer = Color(0xffd4ebe5), onPrimaryContainer = Color(0xff104b42),
    surface = Color(0xfffafbf9), surfaceContainer = Color(0xffeef2ef), surfaceContainerLow = Color(0xfff3f6f3),
    onSurface = Color(0xff1a2b29), onSurfaceVariant = Color(0xff4e615d), outlineVariant = Color(0xffd0dcd7))
private val dark = darkColorScheme(primary = Color(0xff8bd7c7), onPrimary = Color(0xff103b34),
    primaryContainer = Color(0xff254b44), onPrimaryContainer = Color(0xffc1f0e4),
    surface = Color(0xff15201e), surfaceContainer = Color(0xff22312d), surfaceContainerLow = Color(0xff1b2926),
    onSurface = Color(0xffe1eae5), onSurfaceVariant = Color(0xffb4c7be), outlineVariant = Color(0xff3a4a44))

@Composable
fun DesktopScreen(s: ScreenState, send: (Action) -> Unit, browse: () -> String?, backupBody: @Composable () -> Unit, backupBar: (@Composable () -> Unit)?) {
    val darkMode = when (s.prefs.theme) { Theme.System -> isSystemInDarkTheme(); Theme.Dark -> true; Theme.Light -> false }
    MaterialTheme(colorScheme = if (darkMode) dark else light, typography = desktopTypography) {
        Surface(Modifier.fillMaxSize()) {
            Column {
                Row(Modifier.weight(1f)) {
                    Column(Modifier.width(204.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = 12.dp, vertical = 20.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 8.dp)) {
                            Surface(shape = RoundedCornerShape(9.dp), color = MaterialTheme.colorScheme.primary) {
                                Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) { Glyph(Page.DEVICES) }
                            }
                            Spacer(Modifier.width(10.dp))
                            Text(Product.name, fontWeight = FontWeight.SemiBold)
                        }
                        Spacer(Modifier.height(32.dp))
                        listOf(Page.OVERVIEW, Page.DEVICES, Page.WIRELESS, Page.INFO).forEach {
                            Nav(it, s.page, send, enabled = it != Page.INFO || s.selected != null)
                        }
                        Spacer(Modifier.height(10.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(10.dp))
                        Nav(Page.BACKUP, s.page, send)
                        Nav(Page.RESTORE, s.page, send, enabled = false)
                        Spacer(Modifier.weight(1f))
                        Nav(Page.SETTINGS, s.page, send)
                        Nav(Page.ABOUT, s.page, send)
                    }
                    VerticalDivider()
                    Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 28.dp, vertical = 22.dp)) {
                        Text(s.page.title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(18.dp))
                        s.notice?.let { Notice(it); Spacer(Modifier.height(8.dp)) }
                        when (s.page) {
                            Page.OVERVIEW -> Overview(s, send)
                            Page.DEVICES -> DeviceList(s, send)
                            Page.SETTINGS -> Settings(s, send, browse)
                            Page.WIRELESS -> Wireless(s, send)
                            Page.BACKUP -> backupBody()
                            Page.RESTORE -> Detail("Coming in Milestone 3")
                            Page.INFO -> Information(s, send)
                            Page.ABOUT -> Text("${Product.name} is a local desktop utility for inspecting authorized Android devices.\n\nVersion 0.1.0  •  Apache License 2.0\n\nThis foundation build supports ADB connectivity and read-only inspection. Directory backup is available after device inspection. Restore is planned.")
                        }
                    }
                }
                HorizontalDivider()
                if (backupBar != null) backupBar() else StatusBar(s, send)
            }
        }
    }
}

@Composable
private fun Nav(page: Page, selected: Page, send: (Action) -> Unit, enabled: Boolean = true) {
    val active = page == selected
    Surface(shape = RoundedCornerShape(7.dp),
        color = if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        contentColor = when {
            !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            active -> MaterialTheme.colorScheme.onPrimaryContainer
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }) {
        Row(Modifier.fillMaxWidth().selectable(active, enabled = enabled, role = Role.Tab) { send(Action.Navigate(page)) }
            .padding(horizontal = 12.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(page)
            Spacer(Modifier.width(12.dp))
            Column {
                Text(page.title, style = MaterialTheme.typography.labelLarge)
                if (page == Page.RESTORE) Text("Coming in Milestone 3", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    Spacer(Modifier.height(3.dp))
}

@Composable
private fun Glyph(page: Page) {
    val color = LocalContentColor.current
    Canvas(Modifier.size(18.dp)) {
        val u = size.width / 20f
        fun line(x: Int, y: Int, a: Int, b: Int) = drawLine(color, Offset(x*u, y*u), Offset(a*u, b*u), 1.6f*u, StrokeCap.Round)
        fun rect(x: Int, y: Int, w: Int, h: Int) = drawRoundRect(color, Offset(x*u,y*u), Size(w*u,h*u),
            CornerRadius(1.4f*u), style = Stroke(1.5f*u))
        when (page) {
            Page.OVERVIEW -> { rect(2,2,6,6); rect(12,2,6,6); rect(2,12,6,6); rect(12,12,6,6) }
            Page.BACKUP, Page.RESTORE -> { rect(2,5,16,13); line(6,2,14,2); line(7,10,13,10) }
            Page.DEVICES -> { rect(5,1,10,18); line(9,16,11,16) }
            Page.WIRELESS -> { listOf(8f,5f).forEach { r -> drawArc(color, 220f, 100f, false,
                Offset((10-r)*u,(15-r)*u), Size(2*r*u,2*r*u), style = Stroke(1.7f*u)) }; drawCircle(color,1.5f*u,Offset(10*u,15*u)) }
            Page.SETTINGS -> { line(2,5,18,5); line(2,14,18,14); rect(5,3,3,4); rect(12,12,3,4) }
            Page.INFO, Page.ABOUT -> { drawCircle(color,8*u, style = Stroke(1.5f*u)); line(10,9,10,14); drawCircle(color,u,Offset(10*u,6*u)) }
        }
    }
}

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
}
@Composable internal fun Heading(text: String) = Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
@Composable internal fun Detail(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
@Composable internal fun Notice(text: String) = Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(6.dp)) {
    Text(text, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Overview(s: ScreenState, send: (Action) -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button({ send(Action.Navigate(Page.BACKUP)) }) { Text("New backup") }
            OutlinedButton({}, enabled = false) { Text("Restore") }
        }
        Panel {
            Heading("Android Debug Bridge")
            Text(s.installation?.let { "ADB ${it.version}" } ?: if (s.searching) "Searching for ADB…" else "Setup required",
                style = MaterialTheme.typography.headlineSmall)
            Detail(s.installation?.path?.toString() ?: s.discoveryError ?: "Checking executable locations.")
            if (s.installation != null) Detail("Platform Tools  ${s.installation.revision ?: "Unknown version"}")
            TextButton({ send(Action.Navigate(Page.SETTINGS)) }) { Text("Configure ADB") }
        }
        Panel {
            Heading("Device connections")
            val n = s.inventory?.takeIf { it.devices.isNotEmpty() || it.malformedRows == 0 }?.devices?.size
            Text(when (n) { null -> "Inventory unavailable"; 0 -> "No connected devices"; 1 -> "1 connected device"; else -> "$n connected devices" },
                style = MaterialTheme.typography.headlineSmall)
            Detail(s.listError ?: s.inventory?.let { "${it.devices.count { d -> d.mode == DeviceMode.AUTHORIZED }} authorized for debugging" }
                ?: "An active ADB server is required to list devices.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ send(Action.Start) }) { Text("Set up a device") }
                TextButton({ send(Action.Navigate(Page.WIRELESS)) }) { Text("Wireless debugging") }
            }
        }
        Panel {
            Heading("Device capabilities")
            val report = s.info
            if (report == null) {
                Detail("Inspect an authorized device to check access and provider availability.")
            } else {
                Detail("Root  •  ${report.root.label}")
                Detail("Companion  •  Not evaluated")
                val capabilities = report.capabilities(s.nonRoot).map { it.backup }
                Detail("Backup capability checks  •  " + Availability.entries.joinToString("  •  ") { availability ->
                    "${capabilities.count { it.availability == availability }} ${availability.label.lowercase()}"
                })
                TextButton({ send(Action.Navigate(Page.INFO)) }) { Text("View device diagnostics") }
            }
        }
    }
}

@Composable
private fun StatusBar(s: ScreenState, send: (Action) -> Unit) {
    val stage = s.stage
    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow).padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stage?.let { "Device setup  •  Step ${it.ordinal + 1} of ${Stage.entries.size}  •  ${it.title}" }
                ?: (s.selected?.let { "Selected device  •  ${it.serial}" } ?: "No device selected"),
                style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (stage != null) WizardSteps(Stage.entries.map { it.title }, stage.ordinal)
            val progress = s.progress
            if (progress != null) {
                Detail("${progress.phase}  •  ${progress.completed}/${progress.total} checks")
                LinearProgressIndicator(progress = { progress.completed.toFloat()/progress.total }, modifier = Modifier.width(200.dp))
            } else if (stage != null) {
                val completed = if (stage == Stage.INSPECT && s.info != null) Stage.entries.size else stage.ordinal
                Detail("$completed completed  •  ${Stage.entries.size - completed} remaining")
            } else Detail(s.installation?.let { "ADB ${it.version}" } ?: if (s.searching) "Checking ADB…" else "ADB setup required")
        }
        if (stage != null) {
            if (s.page != stage.page) TextButton({ send(Action.Navigate(stage.page)) }) { Text("Return to setup") }
            TextButton({ send(Action.Cancel) }) { Text("Cancel") }
            OutlinedButton({ send(Action.Back) }, enabled = stage != Stage.TOOLS) { Text("Back") }
            Button({ send(Action.Next) }, enabled = s.page == stage.page && when (stage) {
                Stage.TOOLS -> s.installation != null
                Stage.DEVICE -> s.selected != null
                Stage.INSPECT -> s.info != null && s.progress == null
            }) { Text(when (stage) { Stage.TOOLS -> "Next"; Stage.DEVICE -> "Inspect"; Stage.INSPECT -> "Finish" }) }
        }
    }
}
