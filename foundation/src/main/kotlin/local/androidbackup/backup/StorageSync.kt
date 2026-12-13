package local.androidbackup.backup

import java.nio.channels.FileChannel
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*

internal interface StorageSync {
    val supportsDirectories: Boolean
    fun file(path: Path)
    fun directory(path: Path)
}

internal object HostSync : StorageSync {
    // The Windows JDK cannot open a directory as a FileChannel.
    override val supportsDirectories = java.io.File.separatorChar != '\\'

    override fun file(path: Path) {
        FileChannel.open(path, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
    }

    override fun directory(path: Path) {
        if (supportsDirectories)
            FileChannel.open(path, READ, NOFOLLOW_LINKS).use { it.force(true) }
    }
}
