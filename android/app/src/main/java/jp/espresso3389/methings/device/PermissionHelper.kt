package jp.espresso3389.methings.device

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Suspends until Android runtime permissions are granted or denied,
 * launching a lightweight translucent Activity when invoked from a background tool.
 */
object PermissionHelper {
    private val nextRequestId = AtomicInteger(100)
    private val waiters = ConcurrentHashMap<Int, CompletableDeferred<Boolean>>()

    fun hasAll(context: Context, permissions: List<String>): Boolean =
        permissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

    suspend fun ensurePermissions(
        context: Context,
        permissions: List<String>,
        timeoutMs: Long = 30_000L,
    ): Boolean {
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return true

        val reqId = nextRequestId.incrementAndGet()
        val deferred = CompletableDeferred<Boolean>()
        waiters[reqId] = deferred

        val intent = Intent(context, PermissionRequestActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(PermissionRequestActivity.EXTRA_REQ_ID, reqId)
            putExtra(PermissionRequestActivity.EXTRA_PERMISSIONS, missing.toTypedArray())
        }
        context.startActivity(intent)

        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        } finally {
            waiters.remove(reqId)
        }
    }

    internal fun onResult(reqId: Int, granted: Boolean) {
        waiters.remove(reqId)?.complete(granted)
    }
}

class PermissionRequestActivity : Activity() {

    companion object {
        const val EXTRA_REQ_ID = "req_id"
        const val EXTRA_PERMISSIONS = "permissions"
    }

    private var reqId: Int = -1
    private var completed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reqId = intent.getIntExtra(EXTRA_REQ_ID, -1)
        val perms = intent.getStringArrayExtra(EXTRA_PERMISSIONS)
        if (reqId < 0 || perms.isNullOrEmpty()) {
            finish()
            return
        }
        ActivityCompat.requestPermissions(this, perms, reqId)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        completed = true
        val allGranted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        PermissionHelper.onResult(reqId, allGranted)
        finish()
    }

    override fun onDestroy() {
        if (!completed && reqId >= 0) {
            PermissionHelper.onResult(reqId, false)
        }
        super.onDestroy()
    }
}
