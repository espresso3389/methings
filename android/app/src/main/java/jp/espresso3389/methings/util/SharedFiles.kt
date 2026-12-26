package jp.espresso3389.methings.util

import android.content.Context
import android.util.Log
import java.io.File
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Files exchanged in chats, which old messages link to as `/files/<name>`.
 *
 * They used to be in the cache, where "Clear cache" or a full device deleted them. The new place is not
 * under `files/` either: recordings would multiply in every backup and snapshot (see docs/BACKUP.md).
 */
class SharedFiles internal constructor(noBackupDir: File, cacheDir: File) {
    constructor(context: Context) : this(context.noBackupFilesDir, context.cacheDir)

    private val home = File(noBackupDir, "shared_files")
    private val old = File(cacheDir, "shared_files")

    /** Where new files go. */
    fun dir(): File = home.apply { mkdirs() }

    /** The file called [name], or null if there is none or [name] leaves the folder. */
    fun find(name: String): File? {
        if (name.isBlank() || name.startsWith('.') || name.contains('/') || name.contains('\\') || name.contains("..")) return null
        return listOf(home, old).map { File(it, name) }.firstOrNull { it.isFile }
    }

    fun list(): List<File> = listOf(home, old).flatMap { it.listFiles().orEmpty().toList() }
        .filter { it.isFile && !it.name.startsWith(".") }.distinctBy { it.name }

    /** Moves files that an earlier version left in the cache. [find] works all the while. */
    fun leaveCache() {
        for (f in old.listFiles().orEmpty()) {
            if (!f.isFile || f.name.startsWith(".")) continue
            val target = File(dir(), f.name)
            runCatching {
                if (target.exists()) return@runCatching
                try {
                    Files.move(f.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (e: FileSystemException) {
                    // Android counts the cache separately, which can forbid a plain move out of it.
                    copyThenDelete(f, target)
                }
            }.onFailure {
                runCatching { Log.w(TAG, "Failed to move ${f.name} out of cache", it) }
            }
        }
    }

    internal fun copyThenDelete(from: File, to: File) {
        val part = File(dir(), ".moving_${from.name}")
        try {
            Files.copy(from.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            Files.move(part.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally { part.delete() }
        from.delete()
    }

    private companion object {
        private const val TAG = "SharedFiles"
    }
}
