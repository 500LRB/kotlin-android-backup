package local.androidbackup.desktop

import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.androidbackup.adb.*
import local.androidbackup.device.AndroidBridge
import local.androidbackup.device.allowsLegacyQueries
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
    val profiles = DeviceProfiles(appDir.resolve("profiles"))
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
                    discovery::find, { AndroidBridge(it, runner) }, { withContext(Dispatchers.IO) { settings.save(it) } }, profiles = profiles,
                    tools = ManagedTools(appDir.resolve("platform-tools"), windows, discovery))
            }
            val screen by workspace.state.collectAsState()
            val inspected = screen.info
            val installation = screen.installation
            val user = inspected?.fields?.get("Current user")?.toIntOrNull()
            val send: (Action) -> Unit = { workspace.dispatch(it) }
            key(inspected, installation) {
                var backupStarted by remember { mutableStateOf(false) }
                val browse = {
                    val dialog = FileDialog(window, "Select the ADB executable", FileDialog.LOAD)
                    try {
                        dialog.isVisible = true
                        dialog.files.firstOrNull()?.absolutePath
                    } finally { dialog.dispose() }
                }
                val pickDirectory = {
                    val chooser = javax.swing.JFileChooser().apply { fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY }
                    if (chooser.showOpenDialog(window) == javax.swing.JFileChooser.APPROVE_OPTION) chooser.selectedFile.toPath() else null
                }
                LaunchedEffect(screen.page) { if (screen.page == Page.BACKUP) backupStarted = true }
                if (inspected != null && inspected.canUseDirectoryWorkflows(screen.prefs.experimentalLegacy) && user != null && installation != null) {
                    val legacy = inspected.fields["API level"]?.toIntOrNull().allowsLegacyQueries(screen.prefs.experimentalLegacy)
                    val engine = remember { local.androidbackup.restore.RestoreEngine(inspected, user, installation, runner, legacy) }
                    val restore = remember { RestoreWizard() }
                    val scope = rememberCoroutineScope()
                    val shell: @Composable (@Composable () -> Unit, (@Composable () -> Unit)?, Boolean, Boolean) -> Unit = { backupBody, backupBar, backingUp, backupBusy ->
                        val restoring = screen.page == Page.RESTORE
                        val transferBusy = backupBusy || restore.busy
                        val dispatch: (Action) -> Unit = { action ->
                            workspace.dispatch(action, transferBusy)
                        }
                        DesktopScreen(screen, dispatch, browse, {
                            if (legacy) Notice("Experimental backup and restore • Device support is untested and may fail.")
                            if (screen.toolsProgress != null || screen.wirelessBusy) Detail("Wait for the active setup operation to finish.")
                            else if (screen.rebooting) Detail("Wait for the reboot request to finish.")
                            else if (restoring) restore.Body(engine, scope, pickDirectory, enabled = !backupBusy)
                            else if (restore.busy) Detail("A restore operation is in progress.")
                            else backupBody()
                        }, when {
                            backingUp -> backupBar
                            restore.busy || restoring -> ({ restore.Bar(engine, scope, !backupBusy && !screen.rebooting && screen.toolsProgress == null && !screen.wirelessBusy) { send(Action.Navigate(Page.OVERVIEW)) } })
                            screen.page == Page.BACKUP && screen.stage == null && !screen.rebooting && screen.toolsProgress == null && !screen.wirelessBusy -> backupBar
                            else -> null
                        }, transferBusy)
                    }
                    if (backupStarted) {
                        val large = screen.prefs.allowLargeBackups
                        val fast = screen.prefs.fastBackup
                        key(large, fast, screen.prefs.exclusions) {
                            val flow = remember {
                                val source = local.androidbackup.backup.BackupSource(inspected.target, user, installation, runner, legacy, large, inspected.fields["API level"]?.toIntOrNull(), inspected.fields["Legacy storage"],
                                    local.androidbackup.backup.Exclusions(screen.prefs.exclusions))
                                BackupWorkflow(source, inspected, large, fast, profiles)
                            }
                            BackupContent(flow, {
                                backupStarted = false
                                send(Action.Navigate(Page.OVERVIEW))
                            }, shell, pickDirectory)
                        }
                    } else shell({}, null, false, false)
                } else {
                    DesktopScreen(screen, send, browse, {
                        Detail(when {
                            inspected?.fields?.get("API level")?.toIntOrNull()?.let { it < 23 } == true ->
                                "Directory backup and restore require Android 6.0 or newer. Experimental operation requires API 8+, opt-in and a confirmed current profile."
                            inspected != null -> "Could not verify the current Android profile. Inspect again to continue."
                            else -> "Inspect an authorized device to continue."
                        })
                        androidx.compose.material3.Button({ send(Action.Start(returnTo = screen.page)) }) { androidx.compose.material3.Text("Set up a device") }
                    }, null)
                }
            }
        }
    }
}
