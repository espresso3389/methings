package jp.espresso3389.methings.device

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class MediaClipboardController(private val context: Context) {

    data class MediaImageResult(
        val id: Long,
        val displayName: String,
        val relativePath: String,
        val width: Int,
        val height: Int,
        val dateAddedSec: Long,
        val base64Jpeg: String,
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    fun hasMediaImagesPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    suspend fun getClipboard(): JSONObject {
        val d = CompletableDeferred<JSONObject>()
        mainHandler.post {
            try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip
                if (clip == null || clip.itemCount == 0) {
                    d.complete(JSONObject().put("ok", true).put("has_text", false).put("text", ""))
                } else {
                    val txt = clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
                    val label = clip.description?.label?.toString().orEmpty()
                    d.complete(
                        JSONObject()
                            .put("ok", true)
                            .put("has_text", txt.isNotEmpty())
                            .put("label", label)
                            .put("text", txt)
                    )
                }
            } catch (e: Exception) {
                d.complete(JSONObject().put("ok", false).put("error", "${e.javaClass.simpleName}: ${e.message}"))
            }
        }
        return withTimeout(5_000L) { d.await() }
    }

    suspend fun setClipboard(text: String, label: String = "me.things"): JSONObject {
        val d = CompletableDeferred<JSONObject>()
        mainHandler.post {
            try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText(label.ifBlank { "me.things" }, text))
                d.complete(JSONObject().put("ok", true).put("length", text.length))
            } catch (e: Exception) {
                d.complete(JSONObject().put("ok", false).put("error", "${e.javaClass.simpleName}: ${e.message}"))
            }
        }
        return withTimeout(5_000L) { d.await() }
    }

    suspend fun listRecentMedia(limit: Int = 10, kind: String = "all"): JSONObject = withContext(Dispatchers.IO) {
        if (!hasMediaImagesPermission()) {
            return@withContext JSONObject()
                .put("ok", false)
                .put("error", "READ_MEDIA_IMAGES permission not granted. Call request_user_action(target=\"media_images\") first.")
        }
        val clamped = limit.coerceIn(1, 50)
        val kindNorm = kind.lowercase().trim()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
        )
        val items = JSONArray()
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            "${MediaStore.Images.Media.DATE_ADDED} DESC",
        )?.use { c ->
            val idxId = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val idxName = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val idxPath = c.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
            val idxDate = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            val idxSize = c.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val idxW = c.getColumnIndex(MediaStore.Images.Media.WIDTH)
            val idxH = c.getColumnIndex(MediaStore.Images.Media.HEIGHT)
            while (c.moveToNext() && items.length() < clamped) {
                val id = c.getLong(idxId)
                val name = c.getString(idxName) ?: ""
                val relPath = if (idxPath >= 0) (c.getString(idxPath) ?: "") else ""
                val isShot = relPath.contains("screenshot", true) || name.contains("screenshot", true)
                if (kindNorm == "screenshots" && !isShot) continue
                if (kindNorm == "photos" && isShot) continue
                items.put(
                    JSONObject()
                        .put("index", items.length())
                        .put("id", id)
                        .put("name", name)
                        .put("relative_path", relPath)
                        .put("is_screenshot", isShot)
                        .put("date_added_sec", c.getLong(idxDate))
                        .put("size_bytes", c.getLong(idxSize))
                        .put("width", if (idxW >= 0) c.getInt(idxW) else 0)
                        .put("height", if (idxH >= 0) c.getInt(idxH) else 0)
                )
            }
        }
        JSONObject()
            .put("ok", true)
            .put("kind", kindNorm)
            .put("count", items.length())
            .put("items", items)
    }

    suspend fun getRecentMediaImage(
        id: Long? = null,
        index: Int = 0,
        kind: String = "all",
        maxDim: Int = 1280,
    ): MediaImageResult = withContext(Dispatchers.IO) {
        if (!hasMediaImagesPermission()) {
            throw SecurityException("READ_MEDIA_IMAGES permission not granted. Call request_user_action(target=\"media_images\") first.")
        }
        var targetId = id
        var displayName = ""
        var relPath = ""
        var dateAdded = 0L
        if (targetId == null || targetId <= 0L) {
            val list = listRecentMedia(limit = (index + 1).coerceIn(1, 50), kind = kind)
            val arr = list.optJSONArray("items")
            if (arr == null || arr.length() <= index) {
                throw IllegalStateException("No matching media item found (kind=$kind, index=$index)")
            }
            val item = arr.getJSONObject(index)
            targetId = item.getLong("id")
            displayName = item.optString("name", "")
            relPath = item.optString("relative_path", "")
            dateAdded = item.optLong("date_added_sec", 0L)
        }
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, targetId)
        val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException("Unable to open image id=$targetId")
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts)
        val origW = opts.outWidth.coerceAtLeast(1)
        val origH = opts.outHeight.coerceAtLeast(1)
        var sample = 1
        while (origW / sample > maxDim * 2 || origH / sample > maxDim * 2) sample *= 2
        val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decOpts)
            ?: throw IllegalStateException("Failed to decode image id=$targetId")
        val scale = minOf(1.0f, maxDim.toFloat() / maxOf(bmp.width, bmp.height).toFloat())
        val finalBmp = if (scale < 0.99f) {
            val nw = (bmp.width * scale).toInt().coerceAtLeast(1)
            val nh = (bmp.height * scale).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bmp, nw, nh, true).also { if (it !== bmp) bmp.recycle() }
        } else bmp
        val outW = finalBmp.width
        val outH = finalBmp.height
        val baos = ByteArrayOutputStream()
        finalBmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
        finalBmp.recycle()
        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        MediaImageResult(
            id = targetId,
            displayName = displayName.ifBlank { "media_$targetId.jpg" },
            relativePath = relPath,
            width = outW,
            height = outH,
            dateAddedSec = dateAdded,
            base64Jpeg = b64,
        )
    }
}
