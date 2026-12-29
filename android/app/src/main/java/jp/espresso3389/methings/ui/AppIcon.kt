package jp.espresso3389.methings.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import java.io.ByteArrayOutputStream

/**
 * The icon this app has on the home screen. Asks Android instead of using a resource: the official release and
 * the others differ in the manifest only, and the bootstrap changes the manifest of a release it signs again.
 */
object AppIcon {
    fun bitmap(c: Context, size: Int = 144): Bitmap = c.packageManager.getApplicationIcon(c.packageName).toBitmap(size, size)

    fun png(c: Context): ByteArray =
        ByteArrayOutputStream().also { bitmap(c).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
}
