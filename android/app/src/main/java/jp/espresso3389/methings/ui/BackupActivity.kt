package jp.espresso3389.methings.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.format.DateFormat
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import java.util.Date
import java.util.Locale
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.R
import jp.espresso3389.methings.backup.BackupFile
import jp.espresso3389.methings.backup.DataBackup
import jp.espresso3389.methings.ui.theme.MethingsColors
import jp.espresso3389.methings.ui.theme.MethingsTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Exports and restores the app's data. A native screen on purpose: the passphrase never passes through
 * the WebView, the local HTTP server or the agent.
 */
class BackupActivity : ComponentActivity() {
    /** Making and restoring are kept on separate screens, so it is always clear which one is going on. */
    private enum class Mode { CHOOSE, MAKE, RESTORE }

    private var mode by mutableStateOf(Mode.CHOOSE)
    private val app get() = application as MethingsApp
    private val backup by lazy { DataBackup(dataDir) }
    private var busy by mutableStateOf<Int?>(null)
    private var message by mutableStateOf<Pair<Boolean, String>?>(null)
    private var picked by mutableStateOf<Uri?>(null)
    private var opened by mutableStateOf<DataBackup.Info?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        setContent { MethingsTheme { Screen() } }
    }

    private fun work(label: Int, block: suspend () -> Unit) {
        if (busy != null) return
        busy = label
        message = null
        lifecycleScope.launch {
            try {
                block()
            } catch (e: Exception) {
                message = false to when (e) {
                    is BackupFile.UnreadableException -> getString(if (e.firstChunk) R.string.backup_err_passphrase else R.string.backup_err_damaged)
                    is BackupFile.NotABackupException -> getString(R.string.backup_err_not_backup)
                    else -> getString(R.string.backup_err_other, e.message ?: e.javaClass.simpleName)
                }
            } finally {
                busy = null
            }
        }
    }

    private fun export(uri: Uri, passphrase: String) = work(R.string.backup_exporting) {
        val packed = withContext(Dispatchers.IO) {
            try {
                val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
                val out = contentResolver.openOutputStream(uri, "wt") ?: error("Cannot write the file")
                val result = out.use { backup.pack(BackupFile.encrypt(it, passphrase), Build.MODEL.orEmpty(), version) }
                // Read it back: a backup that cannot be opened is worse than none.
                read(uri, passphrase) { backup.check(it) }
                result
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
                throw e
            }
        }
        message = true to getString(R.string.backup_exported, packed.files) +
            if (packed.damaged.isEmpty()) "" else "\n" + getString(R.string.backup_exported_damaged, packed.damaged.joinToString("\n"))
    }

    private fun <T> read(uri: Uri, passphrase: String, block: (java.io.InputStream) -> T): T =
        (contentResolver.openInputStream(uri) ?: error("Cannot read the file")).use { block(BackupFile.decrypt(it, passphrase)) }

    private fun open(uri: Uri, passphrase: String) = work(R.string.backup_opening) {
        opened = withContext(Dispatchers.IO) { read(uri, passphrase) { backup.open(it) } }
    }

    private fun toStart() {
        mode = Mode.CHOOSE
        picked = null
        opened = null
        message = null
        lifecycleScope.launch(Dispatchers.IO) { backup.discard() }
    }

    /** The swap happens at the next start, so nothing running now can write into the new data. */
    private fun restartWith(prepare: () -> Unit) {
        if (app.agentRunner.anyRunning.value) {
            message = false to getString(R.string.backup_err_running)
            return
        }
        work(R.string.backup_restarting) {
            withContext(Dispatchers.IO) { prepare() }
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            Runtime.getRuntime().exit(0)
        }
    }

    @Composable
    private fun Screen() {
        val working = busy
        BackHandler(enabled = working != null || mode != Mode.CHOOSE) { if (working == null) toStart() }
        Column(
            Modifier.fillMaxSize().background(MethingsColors.Bg).safeDrawingPadding()
                .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val title = when (mode) {
                Mode.CHOOSE -> R.string.backup_title
                Mode.MAKE -> R.string.backup_export_title
                Mode.RESTORE -> R.string.backup_restore_title
            }
            Text(stringResource(title), style = MaterialTheme.typography.headlineSmall, color = MethingsColors.TextPrimary)
            if (working != null) {
                Body(stringResource(working))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            message?.let { (ok, text) -> Text(text, color = if (ok) MethingsColors.Emerald else MethingsColors.Coral) }
            val info = opened
            when {
                info != null -> Confirm(info, enabled = working == null)
                picked != null -> AskPassphrase(enabled = working == null)
                mode == Mode.MAKE -> Export(enabled = working == null)
                mode == Mode.RESTORE -> Restore(enabled = working == null)
                else -> Choose()
            }
        }
    }

    @Composable
    private fun Choose() {
        Heading(stringResource(R.string.backup_export_title))
        Body(stringResource(R.string.backup_export_summary))
        Button(onClick = { message = null; mode = Mode.MAKE }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.backup_export_title)) }
        Heading(stringResource(R.string.backup_restore_title))
        Body(stringResource(R.string.backup_restore_note))
        OutlinedButton(onClick = { message = null; mode = Mode.RESTORE }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.backup_restore_title)) }
    }

    @Composable
    private fun Export(enabled: Boolean) {
        var pass by remember { mutableStateOf("") }
        var again by remember { mutableStateOf("") }
        val autofill = LocalAutofillManager.current
        val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            if (uri != null) { autofill?.commit(); export(uri, pass); pass = ""; again = "" }
        }
        Body(stringResource(R.string.backup_export_note))
        Passphrase(pass, stringResource(R.string.backup_passphrase, BackupFile.MIN_PASSPHRASE), enabled, new = true) { pass = it }
        Passphrase(again, stringResource(R.string.backup_passphrase_again), enabled, new = true) { again = it }
        if (again.isNotEmpty() && again != pass) Text(stringResource(R.string.backup_passphrase_mismatch), color = MethingsColors.Amber)
        Text(stringResource(R.string.backup_passphrase_warning), color = MethingsColors.Amber, style = MaterialTheme.typography.bodySmall)
        Button(
            onClick = { create.launch("methings-" + DateFormat.format("yyyyMMdd-HHmm", Date()) + ".mtbackup") },
            enabled = enabled && pass.length >= BackupFile.MIN_PASSPHRASE && pass == again,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.backup_export_button)) }
        OutlinedButton(onClick = ::toStart, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.backup_back)) }
    }

    @Composable
    private fun Restore(enabled: Boolean) {
        val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) { message = null; picked = uri }
        }
        Body(stringResource(R.string.backup_restore_note))
        Button(onClick = { choose.launch(arrayOf("*/*")) }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.backup_choose_button))
        }
        if (remember { backup.canUndo() }) {
            Body(stringResource(R.string.backup_undo_note))
            OutlinedButton(onClick = { restartWith { backup.undo() } }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.backup_undo_button))
            }
        }
        OutlinedButton(onClick = ::toStart, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.backup_back)) }
    }

    @Composable
    private fun AskPassphrase(enabled: Boolean) {
        var pass by remember { mutableStateOf("") }
        Body(stringResource(R.string.backup_open_note))
        Passphrase(pass, stringResource(R.string.backup_passphrase_enter), enabled) { pass = it }
        Button(onClick = { picked?.let { open(it, pass) } }, enabled = enabled && pass.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.backup_open_button))
        }
        OutlinedButton(onClick = ::toStart, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.backup_cancel)) }
    }

    @Composable
    private fun Confirm(info: DataBackup.Info, enabled: Boolean) {
        var takeName by remember { mutableStateOf(false) }
        val date = DateFormat.format(DateFormat.getBestDateTimePattern(Locale.getDefault(), "yMMMdHm"), Date(info.createdAtMs)).toString()
        Text(stringResource(R.string.backup_confirm_title), color = MethingsColors.Amber)
        Heading(stringResource(R.string.backup_confirm_from))
        Body(stringResource(R.string.backup_confirm_info, date, info.device, info.appVersion, info.chats))
        Heading(stringResource(R.string.backup_confirm_current))
        Body(stringResource(R.string.backup_confirm_current_note))
        Heading(stringResource(R.string.backup_confirm_after))
        Body(stringResource(R.string.backup_confirm_note))
        Row(
            Modifier.fillMaxWidth().toggleable(takeName, enabled = enabled, role = Role.Checkbox) { takeName = it },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(checked = takeName, onCheckedChange = null)
            Body(stringResource(R.string.backup_take_name))
        }
        Button(onClick = { restartWith { backup.confirm(takeName) } }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.backup_confirm_button))
        }
        OutlinedButton(onClick = ::toStart, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.backup_cancel)) }
    }

    @Composable
    private fun Heading(text: String) = Text(text, style = MaterialTheme.typography.titleMedium, color = MethingsColors.TextPrimary, modifier = Modifier.padding(top = 10.dp))

    @Composable
    private fun Body(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MethingsColors.TextSecondary)

    @Composable
    private fun Passphrase(value: String, label: String, enabled: Boolean, new: Boolean = false, onChange: (String) -> Unit) = OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        enabled = enabled,
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth().semantics { contentType = if (new) ContentType.NewPassword else ContentType.Password },
    )
}
