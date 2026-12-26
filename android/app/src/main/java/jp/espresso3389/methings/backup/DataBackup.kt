package jp.espresso3389.methings.backup

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.SAXParserFactory
import jp.espresso3389.methings.util.AtomicFiles
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.xml.sax.helpers.DefaultHandler

/**
 * Packs what this app stores on the Android side and puts it back. New files are included unless listed here.
 *
 * A restore is prepared in `restore.new` while the app runs and swapped in by [finishPending] at the next
 * start, before anything has read the old data. The data it replaced stays in `restore.old`.
 *
 * With [wholeDevice] it makes and reads snapshots for this very installation instead: they also hold what a
 * backup file must not contain, and come back exactly as they were.
 */
class DataBackup(private val data: File, private val wholeDevice: Boolean = false) {
    data class Info(val createdAtMs: Long, val device: String, val appVersion: String, val chats: Int)
    data class Packed(val files: Int, val damaged: List<String>)

    companion object {
        private val ROOTS = listOf("files", "shared_prefs")

        /** Logs and run state. A restored run marker would resume an old run. */
        private val SKIP = setOf(
            "files/adb_audit.log", "files/voice_audit.log", "files/profileInstalled",
            "files/sessions/active_run.state", "shared_prefs/WebViewChromiumPrefs.xml",
        )

        /** Belongs to this installation: its ADB key, Linux state and local access token. Never leaves the device. */
        private val DEVICE_ONLY = listOf(
            "files/local_adb", "shared_prefs/local_adb_prefs.xml",
            "shared_prefs/termux_bootstrap_prefs.xml", "shared_prefs/remote_access_prefs.xml",
        )

        /** The me.me name and pairings. Two active devices must not share them. */
        private val IDENTITY = listOf("files/peers_mesh.json", "shared_prefs/remote_relay_prefs.xml")

        private const val INFO = "BACKUP.json"
        private const val LIST = "MANIFEST"
        private const val SCHEMA = "methings-backup/v1"
        private const val SNAPSHOT_SCHEMA = "methings-snapshot/v1"
        private const val KEEP_OLD_MS = 7L * 24 * 3600 * 1000

        private fun List<String>.cover(path: String) = any { path == it || path.startsWith("$it/") }
        private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    }

    private val fresh = File(data, "restore.new")
    private val old = File(data, "restore.old")
    private val step = File(data, "restore.step")
    private val schema = if (wholeDevice) SNAPSHOT_SCHEMA else SCHEMA

    private fun paths(): List<String> = ROOTS.flatMap { r ->
        File(data, r).walkTopDown().filter { it.isFile }.map { it.relativeTo(data).invariantSeparatorsPath }.toList()
    }.map { it.removeSuffix(".bak") }.distinct()
        .filterNot { it in SKIP || it.endsWith(".tmp") || (!wholeDevice && DEVICE_ONLY.cover(it)) }.sorted()

    /** While SharedPreferences is writing x.xml, the valid copy is x.xml.bak. */
    private fun source(path: String): File = File(data, "$path.bak").takeIf { it.exists() } ?: File(data, path)

    private fun intact(path: String, b: ByteArray): Boolean = runCatching {
        when {
            path.startsWith("shared_prefs/") && path.endsWith(".xml") ->
                SAXParserFactory.newInstance().newSAXParser().parse(b.inputStream(), DefaultHandler())
            path.endsWith(".json") && !path.startsWith("files/web_apps/") -> {
                val t = JSONTokener(String(b))
                val v = t.nextValue()
                require(v is JSONObject || v is JSONArray)
                require(t.nextClean() == '\u0000')
            }
        }
    }.isSuccess

    /** Closes [out]. A file that stays damaged is packed as it is and reported, so it cannot block every backup. */
    fun pack(out: OutputStream, device: String, appVersion: String, nowMs: Long = System.currentTimeMillis()): Packed {
        val list = StringBuilder()
        val damaged = mutableListOf<String>()
        var n = 0
        ZipOutputStream(out).use { z ->
            fun add(name: String, b: ByteArray) { z.putNextEntry(ZipEntry(name)); z.write(b); z.closeEntry() }
            val paths = paths()
            val chats = paths.count { it.startsWith("files/sessions/") && it.count { c -> c == '/' } == 2 && it.endsWith(".json") }
            add(INFO, JSONObject().put("schema", schema).put("created_at_ms", nowMs).put("device", device)
                .put("app_version", appVersion).put("chats", chats).toString().toByteArray())
            for (p in paths) {
                var bytes: ByteArray? = null
                for (attempt in 1..5) {
                    val f = source(p)
                    if (!f.exists()) { bytes = null; break }
                    bytes = f.readBytes()
                    if (intact(p, bytes)) break
                    if (attempt == 5) damaged += p else Thread.sleep(100) // Probably caught in the middle of a write.
                }
                val b = bytes ?: continue
                add(p, b)
                list.append(sha(b)).append(' ').append(p).append('\n'); n++
            }
            add(LIST, list.toString().toByteArray())
        }
        return Packed(n, damaged)
    }

    /** Checks every file in [zip] against its list, and unpacks into [into] unless that is null. */
    private fun read(zip: InputStream, into: File?): Info {
        val seen = HashMap<String, String>()
        var list: String? = null
        var info: JSONObject? = null
        val z = ZipInputStream(zip)
        while (true) {
            val e = z.nextEntry ?: break
            val b = z.readBytes()
            when (e.name) {
                INFO -> { info = JSONObject(String(b)); continue }
                LIST -> { list = String(b); continue }
            }
            if (ROOTS.none { e.name.startsWith("$it/") } || e.name.split('/').any { it == ".." || it == "." || it.isEmpty() }) {
                throw IOException("Unexpected path: ${e.name}")
            }
            if (into != null) {
                val f = File(into, e.name)
                f.parentFile!!.mkdirs()
                f.outputStream().use { it.write(b); it.fd.sync() }
            }
            seen[e.name] = sha(b)
        }
        val rest = ByteArray(8192)
        while (zip.read(rest) >= 0) { /* Reach the verified end of the encrypted file. */ }
        val i = info ?: throw IOException("Backup has no description")
        if (i.optString("schema") != schema) throw BackupFile.NotABackupException()
        val want = (list ?: throw IOException("Backup is incomplete")).lines().filter { it.isNotEmpty() }
            .associate { it.substring(65) to it.substring(0, 64) }
        if (want != seen) throw IOException("Backup does not match its list")
        return Info(i.optLong("created_at_ms"), i.optString("device"), i.optString("app_version"), i.optInt("chats"))
    }

    /** Throws unless [zip] is complete. Changes nothing. */
    fun check(zip: InputStream): Info = read(zip, null)

    /** Unpacks [zip] beside the current data, which stays untouched. */
    fun open(zip: InputStream): Info {
        discard()
        fresh.mkdirs()
        return try { read(zip, fresh) } catch (e: Throwable) { discard(); throw e }
    }

    /** Drops an opened backup that was not confirmed. */
    fun discard() {
        if (!step.exists()) fresh.deleteRecursively()
    }

    /** Has the opened backup replace the data at the next start. Triggers come back switched off. */
    fun confirm(takeIdentity: Boolean) {
        check(fresh.isDirectory && !step.exists()) { "No opened backup" }
        if (!wholeDevice) adapt(takeIdentity)
        AtomicFiles.writeText(step, "replace")
    }

    /** Takes back [confirm]. Only before [finishPending]. */
    fun withdraw() {
        check(step.readText() == "replace") { "Already replacing" }
        Files.delete(step.toPath())
        discard()
    }

    private fun adapt(takeIdentity: Boolean) {
        for (p in DEVICE_ONLY + (if (takeIdentity) emptyList() else IDENTITY)) {
            File(fresh, p).deleteRecursively()
            val mine = source(p)
            if (mine.exists()) mine.copyRecursively(File(fresh, p).also { it.parentFile!!.mkdirs() }, overwrite = true)
        }
        val triggers = File(fresh, "files/triggers.json")
        if (triggers.exists()) runCatching {
            val a = JSONArray(triggers.readText())
            for (i in 0 until a.length()) a.getJSONObject(i).put("enabled", false)
            triggers.writeText(a.toString())
        }.onFailure { triggers.delete() }
    }

    fun canUndo(): Boolean = old.isDirectory && !step.exists()

    /** Has the data from before the last restore come back at the next start. */
    fun undo() {
        check(canUndo()) { "Nothing to undo" }
        AtomicFiles.writeText(step, "undo")
    }

    /**
     * Carries out a confirmed restore, or completes one that was cut short; every step can be repeated.
     * Must run before anything reads the data. An error is thrown on: going on with half the data would
     * let the app write over the rest.
     */
    fun finishPending(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!step.exists()) return false
        when (step.readText()) {
            "undo" -> {
                if (old.exists()) { fresh.deleteRecursively(); Files.move(old.toPath(), fresh.toPath()) }
                AtomicFiles.writeText(step, "out")
            }
            "replace" -> { old.deleteRecursively(); AtomicFiles.writeText(step, "out") }
        }
        if (step.readText() == "out") {
            moveAll(data, old)
            AtomicFiles.writeText(step, "in")
        }
        moveAll(fresh, data)
        old.mkdirs()
        old.setLastModified(nowMs)
        Files.delete(step.toPath())
        fresh.deleteRecursively()
        return true
    }

    private fun moveAll(from: File, to: File) {
        for (r in ROOTS) for (f in File(from, r).listFiles().orEmpty()) {
            if ("$r/${f.name}" in SKIP) continue
            val target = File(to, "$r/${f.name}")
            target.parentFile!!.mkdirs()
            Files.move(f.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Removes an unconfirmed copy, and the replaced data once it is a week old. */
    fun cleanUp(nowMs: Long = System.currentTimeMillis()) {
        if (step.exists()) return
        fresh.deleteRecursively()
        if (old.exists() && nowMs - old.lastModified() > KEEP_OLD_MS) old.deleteRecursively()
    }
}
