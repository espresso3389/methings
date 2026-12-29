package jp.espresso3389.methings.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import java.security.SecureRandom
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.R
import jp.espresso3389.methings.body.BootstrapLink
import jp.espresso3389.methings.move.Move
import jp.espresso3389.methings.move.Turn
import jp.espresso3389.methings.ui.theme.MethingsColors
import jp.espresso3389.methings.ui.theme.MethingsTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val EXTRA_CODE = "code"
private const val EXTRA_TOKEN = "token"

private fun reason(a: ComponentActivity, e: Throwable): String = when ((e as? Move.Refused)?.reason) {
    "changed", "expired" -> a.getString(R.string.move_err_changed)
    "running" -> a.getString(R.string.move_err_running)
    "space" -> a.getString(R.string.move_err_space)
    "untrusted" -> a.getString(R.string.move_err_untrusted)
    else -> a.getString(R.string.move_err_other, e.message ?: e.javaClass.simpleName)
}

@Composable
private fun Heading(text: String) {
    // Two apps called me.things are involved here. The icon tells which one is talking.
    val c = LocalContext.current
    Image(remember { AppIcon.bitmap(c, 192).asImageBitmap() }, null, Modifier.size(56.dp))
    Text(text, style = MaterialTheme.typography.headlineSmall, color = MethingsColors.TextPrimary)
}

@Composable
private fun Body(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MethingsColors.TextSecondary)

@Composable
private fun Code(code: String) = Text(code, style = MaterialTheme.typography.displayMedium, color = MethingsColors.TextPrimary)

/** All an app shows while it is asleep. Uses nothing from [MethingsApp], which has not been set up. */
class MoveActivity : ComponentActivity() {
    private val code = "%04d".format(SecureRandom().nextInt(10000))
    private var other by mutableStateOf<Turn.Other?>(null)
    private var busy by mutableStateOf(false)
    private var percent by mutableIntStateOf(-1)
    private var problem by mutableStateOf<String?>(null)
    private var confirmWake by mutableStateOf(false)
    private var otherIsDown by mutableStateOf(false)

    private val approve = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val token = r.data?.getStringExtra(EXTRA_TOKEN)
        if (r.resultCode == RESULT_OK && token != null) take(token) else problem = getString(R.string.move_not_moved)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Move.asleep) { restart(exit = false); return }
        enableEdgeToEdge()
        setContent { MethingsTheme { Screen() } }
    }

    override fun onResume() {
        super.onResume()
        if (!busy) lifecycleScope.launch {
            other = withContext(Dispatchers.IO) { Move.ask(applicationContext) }
            // Only the official app has something to go back to.
            if (!BootstrapLink.isBody(this@MoveActivity)) otherIsDown = withContext(Dispatchers.IO) { !Move.otherRuns() }
        }
    }

    private fun restart(exit: Boolean = true) {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        if (exit) Runtime.getRuntime().exit(0) else finish()
    }

    private fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        problem = null
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                restart()
            } catch (e: Exception) {
                problem = reason(this@MoveActivity, e)
            } finally {
                busy = false
                percent = -1
            }
        }
    }

    private fun take(token: String) = work { Move.take(applicationContext, token) { percent = it } }

    private fun ask() {
        problem = null
        val i = Intent().setClassName(Move.other(this), HandOverActivity::class.java.name).putExtra(EXTRA_CODE, code)
        try { approve.launch(i) } catch (e: RuntimeException) { problem = reason(this, e) }
    }

    @Composable
    private fun Screen() {
        val body = BootstrapLink.isBody(this)
        BackHandler(enabled = busy) { }
        Column(
            Modifier.fillMaxSize().background(MethingsColors.Bg).safeDrawingPadding()
                .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val o = other
            Heading(stringResource(R.string.move_asleep_title))
            problem?.let { Text(it, color = MethingsColors.Coral) }
            when {
                busy -> {
                    Body(stringResource(R.string.move_taking))
                    if (percent < 0) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LinearProgressIndicator({ percent / 100f }, Modifier.fillMaxWidth())
                }
                o == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                o is Turn.Other.Says && (o.turn.awake || o.turn == Turn.NEW) -> {
                    Body(stringResource(if (body) R.string.move_in_note else R.string.move_back_note))
                    Code(code)
                    Body(stringResource(R.string.move_code_note))
                    Button(::ask, Modifier.fillMaxWidth()) { Text(stringResource(if (body) R.string.move_in_button else R.string.move_back_button)) }
                    OutlinedButton({ Move.openOther(this@MoveActivity) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.move_open_other)) }
                    if (otherIsDown) {
                        Body(stringResource(R.string.move_other_down))
                        Wake(o)
                    }
                }
                o == Turn.Other.Silent && body -> Body(stringResource(R.string.move_other_too_old))
                else -> {
                    Body(stringResource(if (o == Turn.Other.Silent) R.string.move_other_silent else R.string.move_nobody_awake))
                    if (o != Turn.Other.Absent) OutlinedButton({ Move.openOther(this@MoveActivity) }, Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.move_open_other))
                    }
                    Wake(o)
                }
            }
        }
    }

    @Composable
    private fun Wake(o: Turn.Other) {
        if (confirmWake) Text(stringResource(R.string.move_wake_warning), color = MethingsColors.Amber)
        OutlinedButton({ if (confirmWake) work { Move.wake(applicationContext, o) } else confirmWake = true }, Modifier.fillMaxWidth()) {
            Text(stringResource(if (confirmWake) R.string.move_wake_confirm else R.string.move_wake_button))
        }
    }
}

/** Opened by the other app. A sheet at the bottom, so the number on the asking screen stays visible above it. */
class HandOverActivity : ComponentActivity() {
    private var busy by mutableStateOf(false)
    private var problem by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        window.setGravity(Gravity.BOTTOM)
        // Nothing may cover the text the user agrees to.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(true)
        window.decorView.filterTouchesWhenObscured = true
        setFinishOnTouchOutside(false)
        val code = intent.getStringExtra(EXTRA_CODE).orEmpty()
        if (Move.asleep || callingPackage != Move.other(this) || !Move.trusted(this) || !code.matches(Regex("\\d{4}"))) { finish(); return }
        setContent { MethingsTheme { Sheet(code) } }
    }

    private fun give() {
        problem = null
        if ((application as MethingsApp).agentRunner.anyRunning.value) { problem = getString(R.string.move_err_running); return }
        busy = true
        lifecycleScope.launch {
            try {
                val token = withContext(Dispatchers.IO) { Move.offer(applicationContext) }
                setResult(RESULT_OK, Intent().putExtra(EXTRA_TOKEN, token))
                finish()
            } catch (e: Exception) {
                problem = reason(this@HandOverActivity, e)
                busy = false
            }
        }
    }

    @Composable
    private fun Sheet(code: String) {
        BackHandler(enabled = busy) { }
        Column(
            Modifier.fillMaxWidth().background(MethingsColors.Surface).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val body = BootstrapLink.isBody(this@HandOverActivity)
            Heading(stringResource(if (body) R.string.move_give_back_title else R.string.move_give_title))
            Code(code)
            Body(stringResource(R.string.move_give_note))
            problem?.let { Text(it, color = MethingsColors.Coral) }
            if (busy) {
                Body(stringResource(R.string.move_preparing))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                Button(::give, Modifier.fillMaxWidth()) { Text(stringResource(R.string.move_give_button)) }
                OutlinedButton(::finish, Modifier.fillMaxWidth()) { Text(stringResource(R.string.move_give_cancel)) }
            }
        }
    }
}
