package local.androidbackup.backup

const val REMOVABLE = "Removable storage"
internal val publicFolders = listOf("DCIM", "Pictures", "Movies", "Music", "Download", "Documents")
private val volumeId = Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}|[0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}")

// Require independent agreement between the volume record, profile, UUID and mount path.
// Vendor dumps without these fields cannot establish which profile owns the mount.
internal fun mountedVolumes(dump: String, user: Int): Set<String> {
    val records = dump.split(Regex("""(?m)^\s*VolumeInfo\{""")).drop(1)
    return records.mapNotNull { record ->
        if (!record.startsWith("public:")) return@mapNotNull null
        val fields = record.split(Regex("""\s+"""))
        fun field(key: String) = fields.singleOrNull { it.startsWith("$key=") }?.substringAfter('=')
        val uuid = field("fsUuid") ?: return@mapNotNull null
        if (!volumeId.matches(uuid) || field("type") != "PUBLIC" ||
            field("state") !in setOf("MOUNTED", "MOUNTED_READ_ONLY") ||
            field("mountUserId") != user.toString() || field("path") != "/storage/$uuid") null
        else uuid
    }.toSet()
}

internal fun removableVolume(path: String): String {
    require(path.startsWith("/storage/"))
    val components = path.removePrefix("/storage/").split('/')
    require(volumeId.matches(components.first()) && components.getOrNull(1) in publicFolders) {
        "Invalid removable storage location."
    }
    return components.first()
}

// Never reuse a source mount as a target. Map cards into distinct public subfolders.
internal fun removableDestination(path: String): String {
    val uuid = removableVolume(path)
    val relative = path.removePrefix("/storage/$uuid/")
    val folder = relative.substringBefore('/')
    return "$folder/Volume-$uuid" + relative.removePrefix(folder)
}

class Exclusions(val patterns: List<String>) {
    init {
        require(patterns.size <= 32 && patterns.all { it.isNotBlank() && it.length <= 128 &&
            it.none(Char::isISOControl) && '/' !in it }) {
            "Use up to 32 file or folder name patterns, each up to 128 characters without slashes."
        }
    }

    fun excludes(relative: String): Boolean = patterns.isNotEmpty() &&
        relative.split('/').any { name -> patterns.any { glob(it, name) } }

    // Match one component at a time without compiling user-provided regular expressions.
    private fun glob(pattern: String, name: String): Boolean {
        var p = 0
        var n = 0
        var star = -1
        var retry = 0
        while (n < name.length) {
            when {
                pattern.getOrNull(p) == '*' -> { star = p++; retry = n }
                pattern.getOrNull(p) == '?' || pattern.getOrNull(p) == name[n] -> { p++; n++ }
                star >= 0 -> { p = star + 1; n = ++retry }
                else -> return false
            }
        }
        return pattern.drop(p).all { it == '*' }
    }
}

internal fun checkVolumeDestinations(items: List<Capture>) {
    if (items.none { it.choice.category == REMOVABLE }) return
    val targets = mutableSetOf<String>()
    val files = mutableSetOf<String>()
    for (item in items) {
        val category = item.choice.category
        if (category !in publicFolders && category != REMOVABLE) continue
        val dirs = item.directories.toSet()
        for (path in item.directories + item.parts.map { it.path }) {
            val relative = if (category == REMOVABLE) removableDestination(path)
                else category + path.substringAfter("/$category")
            if (path !in dirs) files.add(relative)
            require(targets.add(relative)) { "Overlapping volume destinations. Back up these selections separately." }
        }
    }
    for (target in targets) {
        var parent = target.substringBeforeLast('/', "")
        while (parent.isNotEmpty()) {
            require(parent !in files) { "A file blocks a volume destination." }
            parent = parent.substringBeforeLast('/', "")
        }
    }
}
