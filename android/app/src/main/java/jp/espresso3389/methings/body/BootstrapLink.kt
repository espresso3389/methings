package jp.espresso3389.methings.body

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import jp.espresso3389.methings.BuildConfig
import jp.espresso3389.methings.backup.DataBackup
import jp.espresso3389.methings.move.Move
import jp.espresso3389.methings.service.DebugBridgeServer

/**
 * Ties this app to the bootstrap that signed and installed it, which revives it or rolls it back.
 * Does nothing in the official app. See docs/BOOTSTRAP.md.
 */
object BootstrapLink {
    private const val TAG = "BootstrapLink"
    private const val HOME = "http://127.0.0.1:33390/"
    private const val PROOF_WAIT_S = 5L
    private const val TROUBLE_WAIT_S = 3L
    private const val TIE = 1
    private const val SNAPSHOT = 2
    private const val NEWS = 3

    /** A bootstrap renames the app when it signs it with the key of this device. */
    fun isBody(c: Context): Boolean = c.packageName != BuildConfig.APPLICATION_ID

    private val later = Handler(Looper.getMainLooper())
    private lateinit var app: Context

    /** The package that proved to hold our signing key. Null when there is none. */
    @Volatile private var boot: String? = null

    private fun uri(vararg path: String): Uri =
        Uri.parse("content://$boot.vault").buildUpon().apply { path.forEach(::appendPath) }.build()
    private fun call(method: String, arg: String? = null, extras: Bundle? = null): Bundle? =
        app.contentResolver.call(uri(), method, arg, extras)
    private fun say(message: String) { runCatching { call("say", message) } }
    private fun version(): Long = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode

    private fun find(): String? {
        val pm = app.packageManager
        val installer = pm.getInstallSourceInfo(app.packageName).installingPackageName ?: return null
        val signer = pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo?.apkContentsSigners?.singleOrNull() ?: return null
        val key = java.security.cert.CertificateFactory.getInstance("X.509")
            .generateCertificate(signer.toByteArray().inputStream()).publicKey
        val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val proof = app.contentResolver
            .call(Uri.parse("content://$installer.vault"), "prove", null, Bundle().apply { putByteArray("nonce", nonce) })
            ?.getByteArray("proof") ?: return null
        return installer.takeIf { BootstrapProof.holds(key, nonce, proof) }
    }

    /** True once the bootstrap knows that this version works. Later errors are not about the start. */
    @Volatile private var started = false

    /**
     * Tells the bootstrap why this app could not start, so that the agent that built it can find the cause.
     * Runs first, because an error can come from anything after it.
     */
    fun reportStartupErrors(c: Context) {
        if (!isBody(c)) return
        app = c.applicationContext ?: c
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            if (!started) runCatching { trouble(StartupError.describe(error)) }
            next?.uncaughtException(thread, error)
        }
    }

    /** Waits only briefly: a bootstrap that hangs must not keep a broken process alive. */
    private fun trouble(what: String) {
        val told = CompletableFuture<Unit>()
        kotlin.concurrent.thread(name = "startup-error") {
            runCatching {
                if (boot == null) boot = find()
                if (boot != null) call("trouble", what, Bundle().apply { putLong("code", version()) })
            }
            told.complete(Unit)
        }
        runCatching { told.get(TROUBLE_WAIT_S, TimeUnit.SECONDS) }
    }

    /** Finds the bootstrap and takes back the data it offers. Runs before anything reads the data. */
    fun prepare(c: Context, dataDir: File) {
        if (!isBody(c)) return
        app = c.applicationContext ?: c
        // A bootstrap that hangs must not keep the app from starting.
        val found = CompletableFuture<String?>()
        kotlin.concurrent.thread(name = "find-bootstrap") {
            found.complete(runCatching { find() }.onFailure { Log.w(TAG, "No bootstrap: $it") }.getOrNull())
        }
        boot = runCatching { found.get(PROOF_WAIT_S, TimeUnit.SECONDS) }.getOrNull()
        if (boot == null) { Log.w(TAG, "Running without a bootstrap"); return }

        val offer = runCatching { app.contentResolver.openFileDescriptor(uri("restore"), "r") }.getOrNull() ?: return
        val data = DataBackup(dataDir, wholeDevice = true)
        runCatching {
            ParcelFileDescriptor.AutoCloseInputStream(offer).use { data.open(it) }
            data.confirm(takeIdentity = true)
            // Tell the bootstrap before the swap. An offer that stays open would replace newer data next time.
            try { call("restored") } catch (e: Exception) { data.withdraw(); throw e }
        }.onFailure { say("Restore failed, data untouched: $it") }
        data.finishPending()
    }

    /** Private key and certificate of our Wireless debugging pairing, if there is one. */
    var pairing: () -> Pair<ByteArray, ByteArray>? = { null }

    /** Lets the bootstrap use the pairing from Easy Setup, so that updates and repairs need nobody. */
    fun sharePairing() {
        if (boot == null) return
        kotlin.concurrent.thread(name = "share-pairing") {
            runCatching {
                val (key, cert) = pairing() ?: return@thread
                call("adb", null, Bundle().apply { putByteArray("key", key); putByteArray("cert", cert) })
            }.onFailure { Log.w(TAG, "Pairing not shared: $it") }
        }
    }

    /** Lets the bootstrap's screen mention that permissions came along with a move. */
    fun reportInherited() { if (boot != null) runCatching { call("inherited") } }

    private lateinit var onAnswer: (BuildAnswer) -> Unit
    private val answers = Executors.newSingleThreadExecutor()

    /** Fetches what became of our builds. An answer stays with the bootstrap until [onAnswer] has returned. */
    private fun fetchAnswers() = answers.execute {
        runCatching {
            while (true) {
                val answer = BuildAnswer.of(call("answer")) ?: break
                onAnswer(answer)
                call("answer", answer.id)
            }
        }.onFailure { Log.w(TAG, "Answer not passed on: $it") }
    }

    /**
     * Reports this app as healthy once its own server answers, and then keeps the link.
     * [onAnswer] runs on a thread of its own and may take its time.
     */
    fun start(onAnswer: (BuildAnswer) -> Unit) {
        this.onAnswer = onAnswer
        if (boot != null) report()
    }

    private val late = Executors.newSingleThreadExecutor()

    /**
     * The bootstrap is looking for this app. If it was not there or too slow when this app started, it knows nothing
     * of it and would take it for broken.
     */
    fun foundBy() {
        if (boot != null || !::onAnswer.isInitialized) return
        late.execute {
            if (boot != null) return@execute
            boot = runCatching { find() }.onFailure { Log.w(TAG, "No bootstrap: $it") }.getOrNull()
            if (boot != null) report()
        }
    }

    private fun report() {
        kotlin.concurrent.thread(name = "bootstrap-link") {
            val page = waitForPage()
            runCatching {
                call("heartbeat", null, Bundle().apply {
                    putLong("code", version()); putString("state", "server ok, page $page bytes")
                })
                started = true
                sharePairing()
                if (Move.justArrived(app)) say("Data moved in, snapshot: ${deposit("moved in")}")
            }.onSuccess { later.post(::tie) }.onFailure { Log.w(TAG, "Heartbeat failed: $it") }
        }
    }

    /** An app that sleeps is healthy without a server, and must be left alone when its process ends. */
    fun reportAsleep() {
        if (!::app.isInitialized) return // Only a body has set it.
        kotlin.concurrent.thread(name = "bootstrap-asleep") {
            if (boot == null) boot = runCatching { find() }.getOrNull()
            sleeping()
        }
    }

    /** Android did not let this app start in the background. It works as soon as the user opens it. */
    fun reportRefused(why: Exception) {
        Log.w(TAG, "Start refused: $why")
        refused = true
        if (boot != null) kotlin.concurrent.thread(name = "bootstrap-refused") {
            runCatching { call("refused") }.onFailure { Log.w(TAG, "Refusal not reported: $it") }
        }
    }
    @Volatile private var refused = false

    /** Must be called before the process ends, or the bootstrap would revive it as a crashed one. */
    internal fun sleeping() {
        if (boot == null) return
        runCatching {
            call("heartbeat", null, Bundle().apply {
                putLong("code", version()); putString("state", "asleep"); putBoolean("asleep", true)
            })
        }.onFailure { Log.w(TAG, "Heartbeat failed: $it") }
    }

    /** From now on the bootstrap expects this app to run, and rescues it if the start fails. */
    internal fun waking() {
        if (boot != null) runCatching { call("waking") }.onFailure { Log.w(TAG, "Waking not reported: $it") }
    }

    /**
     * Waits until our own server returns the real page, and returns its size. An error page or a stub is much smaller.
     * While another app holds the port, its page would look just as good, so that one does not count.
     */
    private fun waitForPage(): Int {
        var tries = 0
        while (true) {
            val size = if (!DebugBridgeServer.isListening) 0 else runCatching {
                val u = URL(HOME).openConnection() as HttpURLConnection
                u.connectTimeout = 500; u.readTimeout = 3000
                try { if (u.responseCode == 200) u.inputStream.use { s -> s.readBytes().size } else 0 } finally { u.disconnect() }
            }.getOrDefault(0)
            if (size > 10_000) return size
            // Report it, but go on: the user may open an app that Android did not let start in the background.
            if (++tries == 60 && !refused) trouble("The app started, but its own server at $HOME did not return the page.")
            Thread.sleep(if (tries < 60) 250 else 1000)
        }
    }

    /** Hands a copy of all data to the bootstrap. */
    @Synchronized private fun deposit(reason: String): String = runCatching {
        val name = UUID.randomUUID().toString()
        val sha = MessageDigest.getInstance("SHA-256")
        val zip = File.createTempFile("snapshot", ".zip", app.cacheDir)
        try {
            val packed = DataBackup(File(app.applicationInfo.dataDir), wholeDevice = true)
                .pack(zip.outputStream(), android.os.Build.MODEL.orEmpty(), BuildConfig.VERSION_NAME)
            val fd = checkNotNull(app.contentResolver.openFileDescriptor(uri("deposit", name), "w"))
            ParcelFileDescriptor.AutoCloseOutputStream(fd).use { out ->
                val digest = DigestOutputStream(out, sha)
                zip.inputStream().use { it.copyTo(digest) }
                digest.flush()
                out.fd.sync()
            }
            call("commit", name, Bundle().apply {
                putByteArray("sha", sha.digest()); putLong("code", version())
                putString("reason", reason); putInt("files", packed.files)
            })
            if (packed.damaged.isNotEmpty()) say("Damaged files in this snapshot: ${packed.damaged}")
            "OK"
        } finally { zip.delete() }
    }.getOrElse { "failed: $it" }

    /**
     * Hands a new build of this app to the bootstrap. Throws if it was not accepted. The answer goes to the chat [sessionId].
     * True if it is being installed now, false if the user decides about it there.
     */
    fun propose(apk: File, note: String, sessionId: String): Boolean {
        checkNotNull(boot) { "There is no bootstrap to install this build" }
        check(call("propose")?.getBoolean("ready") == true) { "The bootstrap is too old to accept builds. Update it first" }
        val name = UUID.randomUUID().toString()
        val sha = MessageDigest.getInstance("SHA-256")
        val fd = checkNotNull(app.contentResolver.openFileDescriptor(uri("deposit", name), "w"))
        ParcelFileDescriptor.AutoCloseOutputStream(fd).use { out ->
            DigestOutputStream(out, sha).let { digest -> apk.inputStream().use { it.copyTo(digest) }; digest.flush() }
        }
        val answer = call("propose", name, Bundle().apply { putByteArray("sha", sha.digest()); putString("note", note); putString("tag", sessionId) })
        check(answer?.getBoolean("ok") == true) { "The bootstrap refused this build: ${answer?.getString("error")}" }
        return answer.getBoolean("auto")
    }

    /** Its owner hears at once when this process dies. */
    private val life = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != SNAPSHOT && code != NEWS) return super.onTransact(code, data, reply, flags)
            val caller = app.packageManager.getPackagesForUid(getCallingUid()).orEmpty()
            if (getCallingUid() == Process.myUid() || boot !in caller) throw SecurityException("Bootstrap only")
            if (code == NEWS) { fetchAnswers(); return true }
            val result = deposit(data.readString().orEmpty())
            reply?.writeNoException()
            reply?.writeString(result)
            return true
        }
    }

    private val guard = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeStrongBinder(life)
                binder.transact(TIE, data, reply, 0)
                reply.readException()
                fetchAnswers()
            } catch (e: Exception) {
                Log.w(TAG, "Tie failed: $e")
            } finally {
                data.recycle(); reply.recycle()
            }
        }
        override fun onServiceDisconnected(name: ComponentName) = retie()
        override fun onBindingDied(name: ComponentName) = retie()
    }

    private fun retie() {
        later.removeCallbacksAndMessages(null)
        later.postDelayed({ runCatching { app.unbindService(guard) }; tie() }, 1000)
    }

    private fun tie() {
        // The bootstrap's code keeps its Java package whatever the application is called.
        val intent = Intent().setClassName(boot ?: return, "org.methings.bootstrap.Guard")
        runCatching { app.bindService(intent, guard, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT) }
            .onFailure { Log.w(TAG, "Bind failed: $it") }
    }
}
