package local.androidbackup.desktop

import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.androidbackup.adb.*
import local.androidbackup.device.AndroidBridge
import java.awt.Dimension
import java.awt.FileDialog
import java.nio.file.Path

fun main() {
    val env = System.getenv()
    val home = Path.of(System.getProperty("user.home"))
    val windows = System.getProperty("os.name").startsWith("Windows", true)
    val config = (if (windows) env["APPDATA"] else env["XDG_CONFIG_HOME"])?.let(Path::of)?.takeIf(Path::isAbsolute)
        ?: home.resolve(if (windows) "AppData/Roaming" else ".config")
    val appDir = config.resolve(Product.id)
    val settings = PreferenceFile(appDir.resolve("preferences.properties"))
    val loaded = runCatching { settings.load() }
    val runner = HostRunner()
    val discovery = Discovery(Locations(windows, home, appDir.resolve("platform-tools"), env), runner)

    application {
        Window(onCloseRequest = ::exitApplication, title = Product.name,
            state = rememberWindowState(width = 1080.dp, height = 730.dp)) {
            SideEffect { window.minimumSize = Dimension(860, 600) }
            val scope = rememberCoroutineScope()
            val workspace = remember {
                Workspace(scope, loaded.getOrDefault(Preferences()), if (loaded.isFailure) "Could not load saved preferences." else null,
                    discovery::find, { AndroidBridge(it, runner) }, { withContext(Dispatchers.IO) { settings.save(it) } })
            }
            val screen by workspace.state.collectAsState()
            val inspected = screen.info
            val installation = screen.installation
            val user = inspected?.fields?.get("Current user")?.toIntOrNull()
            var resumeBackup by remember { mutableStateOf(false) }
            val send: (Action) -> Unit = { action ->
                workspace.dispatch(action)
                if (action == Action.Cancel) resumeBackup = false
                if (resumeBackup && action == Action.Next && screen.stage == Stage.INSPECT && user != null) {
                    resumeBackup = false
                    workspace.dispatch(Action.Navigate(Page.BACKUP))
                }
            }
            key(inspected, installation) {
                var started by remember { mutableStateOf(false) }
                val browse = {
                    val dialog = FileDialog(window, "Select the ADB executable", FileDialog.LOAD)
                    try {
                        dialog.isVisible = true
                        dialog.files.firstOrNull()?.absolutePath
                    } finally { dialog.dispose() }
                }
                LaunchedEffect(screen.page) { if (screen.page == Page.BACKUP) started = true }
                if (started && inspected != null && user != null && installation != null) {
                    val flow = remember { BackupWorkflow(local.androidbackup.backup.BackupSource(inspected.target,user,installation,runner),inspected) }
                    BackupContent(flow, {
                        started = false
                        workspace.dispatch(Action.Navigate(Page.OVERVIEW))
                    }, layout = { content, bar, operating ->
                        DesktopScreen(screen, send, browse, content,
                            if (operating || (screen.page == Page.BACKUP && screen.stage == null)) bar else null)
                    }) {
                        val chooser = javax.swing.JFileChooser().apply { fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY }
                        if (chooser.showOpenDialog(window) == javax.swing.JFileChooser.APPROVE_OPTION) chooser.selectedFile.toPath() else null
                    }
                } else {
                    DesktopScreen(screen, send, browse, {
                        Detail("Inspect an authorized device to select its apps and files.")
                        androidx.compose.material3.Button({ resumeBackup = true; send(Action.Start) }) { androidx.compose.material3.Text("Set up a device") }
                    }, null)
                }
            }
        }
    }
}
