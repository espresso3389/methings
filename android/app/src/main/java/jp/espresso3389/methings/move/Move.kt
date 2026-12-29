package jp.espresso3389.methings.move

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import jp.espresso3389.methings.BuildConfig
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.backup.DataBackup
import jp.espresso3389.methings.body.BootstrapLink
import jp.espresso3389.methings.service.AgentForegroundService
import jp.espresso3389.methings.util.AtomicFiles
import jp.espresso3389.methings.util.SharedFiles
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/**
 * Moves all data between the official app and the body on one phone, in either direction, and keeps the one
 * that gave it away asleep. Asleep means that nothing runs: no server, relay, trigger or agent.
 * See docs/BOOTSTRAP.md.
 */
object Move {
    private const val TAG = "Move"
    private const val BODY = "jp.espresso3389.methings.body"
    private const val PORT = 33390
    private const val OFFER_MS = 10L * 60 * 1000
    private const val SPARE_BYTES = 200L shl 20

    /** Shown to the user. Anything else that goes wrong is an exception. */
    class Refused(val reason: String) : Exception(reason)

    /** True when this app must not act as the device. Decided once per process, before anything starts. */
    @Volatile var asleep = false
        private set

    fun other(c: Context): String = if (BootstrapLink.isBody(c)) BuildConfig.APPLICATION_ID else BODY
    fun otherInstalled(c: Context): Boolean = runCatching { c.packageManager.getPackageInfo(other(c), 0) }.isSuccess

    // Not in files/: this describes the installation and must not travel with the data.
    private fun dir(c: Context) = File(c.noBackupFilesDir, "move").apply { mkdirs() }
    private fun turnFile(c: Context) = File(dir(c), "turn")
    private fun pinFile(c: Context) = File(dir(c), "other_cert")
    private fun offerFile(c: Context) = File(dir(c), "offer.json")
    private fun outZip(c: Context) = File(dir(c), "out.zip")
    private fun listFile(c: Context) = File(dir(c), "files.json")
    private fun stepFile(c: Context) = File(dir(c), "step")
    private fun inZip(c: Context) = File(dir(c), "in.zip")
    private fun incoming(c: Context) = File(dir(c), "in_files")
    private fun arrivedFile(c: Context) = File(dir(c), "arrived")
    private fun auditFile(c: Context) = File(dir(c), "audit.log")
    private fun whole(c: Context) = DataBackup(c.dataDir, wholeDevice = true)

    @Synchronized
    internal fun appendAudit(file: File, event: String, fields: Map<String, Any?> = emptyMap(), nowMs: Long = System.currentTimeMillis()) {
        runCatching {
            file.parentFile?.mkdirs()
            val entry = JSONObject().put("at_ms", nowMs).put("event", event)
            for ((k, v) in fields) if (v != null) entry.put(k, v)
            file.appendText(entry.toString() + "\n")
        }
    }

    private fun audit(c: Context, event: String, fields: Map<String, Any?> = emptyMap()) =
        appendAudit(auditFile(c), event, fields)

    internal fun isOfferFresh(atMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs - atMs in 0..OFFER_MS

    internal fun offeredFileNames(listFile: File): Set<String> = runCatching {
        val arr = JSONArray(listFile.readText())
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }.toSet()
    }.getOrDefault(emptySet())

    internal fun needsSharedFile(existing: File?, expectedSize: Long, expectedSha: String): Boolean {
        if (existing == null || !existing.isFile || existing.length() != expectedSize) return true
        return expectedSha.isNotEmpty() && sha(existing) != expectedSha
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun sha(f: File): String = MessageDigest.getInstance("SHA-256").also { md ->
        f.inputStream().use { i -> val b = ByteArray(65536); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
    }.digest().let(::hex)

    private fun cert(c: Context, pkg: String): String? = runCatching {
        c.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
            ?.apkContentsSigners?.singleOrNull()?.toByteArray()
    }.getOrNull()?.let { hex(MessageDigest.getInstance("SHA-256").digest(it)) }

    /**
     * The body knows the official certificate. The official app cannot know the key of this phone in advance:
     * it remembers the certificate the user approved last, and listens to no other one.
     */
    fun trusted(c: Context): Boolean {
        val now = cert(c, other(c)) ?: return false
        if (BootstrapLink.isBody(c)) return now == BuildConfig.OFFICIAL_CERT
        return !pinned(c) || pinFile(c).readText() == now
    }

    /**
     * May the user be asked to hand the data over? A new bootstrap signs with a new key, so for the official app
     * another certificate is no reason to refuse. Android lets it appear only after the old body was uninstalled,
     * and [offer] remembers it only after the user agreed.
     */
    fun mayAsk(c: Context): Boolean = if (BootstrapLink.isBody(c)) trusted(c) else cert(c, other(c)) != null

    private fun pinned(c: Context) = pinFile(c).exists()
    private fun pin(c: Context) {
        if (!BootstrapLink.isBody(c)) AtomicFiles.writeText(pinFile(c), checkNotNull(cert(c, other(c))))
    }

    private fun uri(c: Context, vararg path: String): Uri =
        Uri.parse("content://${other(c)}.move").buildUpon().apply { path.forEach(::appendPath) }.build()

    /** Asks the other app. It answers from files, so it can do so while it is starting, or asleep. */
    internal fun ask(c: Context): Turn.Other {
        if (!otherInstalled(c)) return Turn.Other.Absent
        if (!trusted(c)) return Turn.Other.Silent
        val f = CompletableFuture<Turn.Other>()
        thread(name = "move-ask") {
            f.complete(runCatching {
                val b = checkNotNull(c.contentResolver.call(uri(c), "turn", null, null))
                Turn.Other.Says(Turn(b.getBoolean("awake"), b.getLong("number"))) as Turn.Other
            }.onFailure { Log.w(TAG, "No answer: $it") }.getOrDefault(Turn.Other.Silent))
        }
        return runCatching { f.get(4, TimeUnit.SECONDS) }.getOrDefault(Turn.Other.Silent)
    }

    internal fun turn(c: Context): Turn = Turn.read(turnFile(c)) ?: Turn.NEW

    /** Decides whether this app starts up. Runs before anything reads the data. */
    fun start(c: Context): Boolean {
        runCatching { finish(c) }.onFailure { Log.w(TAG, "Move not finished yet", it) }
        val mine = Turn.read(turnFile(c))
        val body = BootstrapLink.isBody(c)
        val awake = when {
            stepFile(c).exists() -> false // The answer of the giving app is still missing.
            mine != null -> mine.awake
            else -> Turn.mayWake(null, ask(c), body)
        }
        if (awake && mine == null) Turn.write(turnFile(c), Turn(true, 1))
        if (!awake || mine == null || !(body || pinned(c))) { asleep = !awake; return awake }

        // Normally only one is awake, so the start does not wait for the other app to say so. Unless this app
        // died early the last time: then it may do so again before the answer is there, and never go to sleep.
        val starting = File(dir(c), "starting")
        if (!starting.createNewFile() && yields(c, mine, body)) { starting.delete(); asleep = true; return false }
        thread(name = "move-check") {
            if (yields(c, mine, body)) exit(c)
            Thread.sleep(10_000)
            starting.delete()
        }
        asleep = false
        return true
    }

    /** Puts this app to sleep if the other one took over later. */
    private fun yields(c: Context, mine: Turn, body: Boolean): Boolean {
        if (Turn.mayWake(mine, ask(c), body)) return false
        Log.w(TAG, "The other me.things took over later, going to sleep")
        audit(c, "auto_sleep", mapOf("turn" to mine.number))
        sleep(c, mine.copy(awake = false))
        return true
    }

    private fun sleep(c: Context, t: Turn) {
        Turn.write(turnFile(c), t)
        BootstrapLink.sleeping()
    }

    /** Everything ends with the process. The next start sees that it has to stay asleep. */
    private fun exit(c: Context) {
        AgentForegroundService.stop(c)
        Thread.sleep(300)
        Runtime.getRuntime().exit(0)
    }

    // ---- giving app ----

    private data class Offer(val token: String, val to: String, val state: String, val sha: String, val atMs: Long)

    /** Changes when a chat, a memory or a chat file changed, but not when a peer was merely seen again. */
    private fun fingerprint(c: Context): String = MessageDigest.getInstance("SHA-256").also { md ->
        (File(c.filesDir, "sessions").listFiles().orEmpty().filter { it.name.endsWith(".json") } + File(c.filesDir, "memory.json"))
            .filter { it.exists() }.sortedBy { it.name }.forEach { md.update(it.name.toByteArray()); md.update(it.readBytes()) }
        SharedFiles(c).list().sortedBy { it.name }.forEach { md.update("${it.name} ${it.length()} ${it.lastModified()}\n".toByteArray()) }
    }.digest().let(::hex)

    /** Called after the user approved. Returns the ticket that only the other app can use. */
    fun offer(c: Context): String {
        offerFile(c).delete()
        val token = UUID.randomUUID().toString()
        val state = fingerprint(c)
        val zip = outZip(c)
        whole(c).pack(zip.outputStream(), android.os.Build.MODEL.orEmpty(), BuildConfig.VERSION_NAME)
        val list = JSONArray()
        for (f in SharedFiles(c).list()) {
            list.put(JSONObject().put("name", f.name).put("size", f.length()).put("time", f.lastModified()).put("sha", sha(f)))
        }
        AtomicFiles.writeText(listFile(c), list.toString())
        pin(c)
        AtomicFiles.writeText(offerFile(c), JSONObject().put("token", token).put("to", other(c)).put("state", state)
            .put("sha", sha(zip)).put("at", System.currentTimeMillis()).toString())
        audit(c, "offer_approved", mapOf(
            "to" to other(c),
            "cert" to cert(c, other(c))?.take(12),
            "shared_files" to list.length(),
        ))
        return token
    }

    private fun offered(c: Context, who: String?, token: String?): Offer {
        val o = offerFile(c).takeIf { it.exists() }?.let { JSONObject(it.readText()) }
        if (o == null || who != o.getString("to") || token != o.getString("token") || !trusted(c)) throw SecurityException("Not approved")
        return Offer(token, who, o.getString("state"), o.getString("sha"), o.getLong("at"))
    }

    internal fun openOffered(c: Context, who: String?, token: String?, path: List<String>): File {
        val o = offered(c, who, token)
        check(turn(c).awake) { "Already moved" }
        if (!isOfferFresh(o.atMs)) {
            outZip(c).delete()
            throw SecurityException("Expired")
        }
        return when (path.firstOrNull()) {
            "data" -> outZip(c)
            "list" -> listFile(c)
            "file" -> path.getOrNull(1)?.takeIf { offeredFileNames(listFile(c)).contains(it) }?.let(SharedFiles(c)::find)
            else -> null
        } ?: throw java.io.FileNotFoundException(path.toString())
    }

    /** The point of no return: from here on this app is asleep. Can be asked again with the same answer. */
    @Synchronized
    internal fun commit(c: Context, who: String?, token: String?, sha: String?): Bundle {
        val o = offered(c, who, token)
        val mine = turn(c)
        val result = when {
            !mine.awake && mine.token == o.token -> "OK"
            !mine.awake -> "asleep"
            sha != o.sha -> "damaged"
            !isOfferFresh(o.atMs) -> "expired"
            (c.applicationContext as MethingsApp).agentRunner.anyRunning.value -> "running"
            fingerprint(c) != o.state -> "changed"
            else -> {
                sleep(c, Turn(false, mine.number, o.token))
                outZip(c).delete()
                thread(name = "move-sleep") { Thread.sleep(300); exit(c) } // After the answer has left.
                "OK"
            }
        }
        audit(c, "commit", mapOf(
            "to" to who,
            "result" to if (!mine.awake && mine.token == o.token) "OK_idempotent" else result,
            "turn" to mine.number,
        ))
        return Bundle().apply { putString("result", result); putLong("number", mine.number) }
    }

    // ---- taking app ----

    /** Fetches everything, has the other app go to sleep, and prepares the swap. The caller restarts the app. */
    fun take(c: Context, token: String, progress: (Int) -> Unit) {
        if (!trusted(c)) throw Refused("untrusted")
        fun open(vararg path: String) = ParcelFileDescriptor.AutoCloseInputStream(
            c.contentResolver.openFileDescriptor(uri(c, *path).buildUpon().appendQueryParameter("token", token).build(), "r")
                ?: throw IOException("Nothing received"))
        stepFile(c).delete()
        incoming(c).deleteRecursively()
        incoming(c).mkdirs()
        val list = JSONArray(open("list").use { String(it.readBytes()) })
        val mine = SharedFiles(c)
        val missing = (0 until list.length()).map { list.getJSONObject(it) }.filter {
            needsSharedFile(mine.find(it.getString("name")), it.getLong("size"), it.optString("sha", ""))
        }
        val bytes = missing.sumOf { it.getLong("size") }
        open("data").use { i ->
            val size = i.channel.size()
            if (c.dataDir.usableSpace < bytes + size * 8 + SPARE_BYTES) throw Refused("space")
            inZip(c).outputStream().use { o -> i.copyTo(o); o.fd.sync() }
        }
        unpack(c)
        var done = 0L
        for (e in missing) {
            val name = e.getString("name")
            if (name.contains('/') || name.contains('\\') || name.contains("..") || name.startsWith(".")) throw IOException("Unexpected name")
            val f = File(incoming(c), name)
            open("file", name).use { i -> f.outputStream().use { o -> i.copyTo(o); o.fd.sync() } }
            val expectedSha = e.optString("sha", "")
            if (f.length() != e.getLong("size") || (expectedSha.isNotEmpty() && sha(f) != expectedSha)) throw Refused("changed")
            f.setLastModified(e.getLong("time"))
            done += f.length()
            if (bytes > 0) progress((done * 100 / bytes).toInt())
        }
        AtomicFiles.writeText(stepFile(c), "asked $token")
        val answer = askCommit(c, token)
        if (answer != "OK") { giveUp(c); throw Refused(answer) }
        audit(c, "move_committed", mapOf("from" to other(c), "shared_files_fetched" to missing.size))
        BootstrapLink.waking()
    }

    private fun unpack(c: Context) {
        whole(c).open(inZip(c).inputStream())
        val fresh = File(c.dataDir, "restore.new")
        for (r in listOf("files", "shared_prefs")) File(fresh, r).walkTopDown()
            .filter { it.isFile && (it.extension == "json" || it.extension == "xml") }.forEach { f ->
                val old = f.readText()
                val new = PathFix.rewrite(old, other(c), c.packageName)
                if (new != old) f.writeText(new)
            }
    }

    private fun giveUp(c: Context) {
        stepFile(c).delete()
        inZip(c).delete()
        incoming(c).deleteRecursively()
        whole(c).discard()
    }

    private fun askCommit(c: Context, token: String): String {
        val b = c.contentResolver.call(uri(c), "commit", token, Bundle().apply { putString("sha", sha(inZip(c))) })
            ?: throw IOException("No answer")
        val r = b.getString("result").orEmpty()
        if (r == "OK") {
            whole(c).confirm(takeIdentity = true)
            AtomicFiles.writeText(stepFile(c), "ready ${b.getLong("number") + 1}")
        }
        return r
    }

    /** Completes a move at startup, also one that was cut short at any point. */
    private fun finish(c: Context) {
        val f = stepFile(c).takeIf { it.exists() } ?: return
        val step = f.readText().split(' ')
        if (step[0] == "asked") {
            // Did the other app go to sleep? If it does not answer, this one stays asleep and asks again later.
            if (!File(c.dataDir, "restore.new").isDirectory) unpack(c)
            if (askCommit(c, step[1]) != "OK") { giveUp(c); return }
        }
        // Said again, because the process may have ended before [take] could. Without it the bootstrap would
        // believe that this app sleeps, and not help if the start fails with the new data.
        BootstrapLink.waking()
        whole(c).finishPending()
        val number = f.readText().split(' ')[1].toLong()
        val home = SharedFiles(c).dir()
        for (x in incoming(c).listFiles().orEmpty()) check(x.renameTo(File(home, x.name))) { "Cannot move ${x.name}" }
        File(c.dataDir, "restore.old").deleteRecursively() // The giving app still has everything.
        pin(c)
        if (BootstrapLink.isBody(c)) AtomicFiles.writeText(arrivedFile(c), "") // Has the bootstrap take a snapshot.
        Turn.write(turnFile(c), Turn(true, number))
        audit(c, "move_completed", mapOf(
            "from" to other(c),
            "cert" to cert(c, other(c))?.take(12),
            "turn" to number,
        ))
        f.delete()
        inZip(c).delete()
        incoming(c).deleteRecursively()
        waitForPort()
    }

    private fun portInUse() = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", PORT), 200) } }.isSuccess

    private fun waitForPort() {
        for (i in 1..20) {
            if (!portInUse()) return
            Thread.sleep(250)
        }
    }

    /**
     * Whether the app in use really runs. It may have broken after the data moved, and then says that it is
     * awake but can never hand anything over. Leaves the bootstrap time to revive it.
     */
    internal fun otherRuns(): Boolean {
        for (i in 1..24) {
            if (portInUse()) return true
            Thread.sleep(250)
        }
        return false
    }

    /** True once after a move into the body. */
    fun justArrived(c: Context): Boolean = arrivedFile(c).delete()

    /** Wakes this app with the data it has. Only when no other one is running; the user has confirmed it. */
    internal fun wake(c: Context, other: Turn.Other) {
        // One that is awake but does not run goes to sleep by itself if it ever starts: its number is lower.
        check(other !is Turn.Other.Says || !other.turn.awake || (!BootstrapLink.isBody(c) && !portInUse())) { "The other app is awake" }
        giveUp(c)
        val next = Turn.next(Turn.read(turnFile(c)), other)
        Turn.write(turnFile(c), next)
        audit(c, "manual_wake", mapOf("other" to other::class.simpleName, "turn" to next.number))
        BootstrapLink.waking()
    }

    fun openOther(c: Context, from: Intent? = null) {
        val i = c.packageManager.getLaunchIntentForPackage(other(c)) ?: return
        if (from?.action == Intent.ACTION_VIEW) i.setAction(Intent.ACTION_VIEW).setData(from.data)
        runCatching { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure { Log.w(TAG, "Cannot open: $it") }
    }
}
