package jp.espresso3389.methings.util

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object AtomicFiles {
    /**
     * Replaces [target] in one step, so a crash leaves either the old or the new text, never a part of it.
     * Synchronized because writers of the same file share one temporary name.
     */
    @Synchronized
    fun writeText(target: File, text: String) {
        val tmp = File(target.absoluteFile.parentFile, "${target.name}.tmp")
        try {
            tmp.outputStream().use {
                it.write(text.toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }
}
