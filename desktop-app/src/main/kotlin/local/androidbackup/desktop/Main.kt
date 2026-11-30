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
            key(inspected, installation) {
                var backupOpen by remember { mutableStateOf(false) }
                if (backupOpen && inspected != null && user != null && installation != null) {
                    val flow = remember { BackupWorkflow(local.androidbackup.backup.BackupSource(inspected.target,user,installation,runner),inspected) }
                    BackupWindow(flow) { backupOpen=false }
                }
                DesktopScreen(screen, workspace::dispatch, newBackup = if (user != null) ({ backupOpen=true }) else null, browse = {
                    val dialog = FileDialog(window, "Select the ADB executable", FileDialog.LOAD)
                    try {
                        dialog.isVisible = true
                        dialog.files.firstOrNull()?.absolutePath
                    } finally { dialog.dispose() }
                })
            }
        }
    }
}
