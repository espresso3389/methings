package jp.espresso3389.methings.script

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Fast native Android Bitmap / Canvas / pixel-level image processing primitives
 * exposed to QuickJS (`run_script`) as `globalThis.img.*`.
 *
 * Designed for low-latency (5-40ms) on-device computer vision inside 20Hz robot/sensor loops
 * without waiting for cloud LLM calls.
 */
class QuickJsImageOps(
    private val cacheDir: File,
    private val onImageProduced: (base64Jpeg: String) -> Unit = {},
) {
    private val outDir: File
        get() = File(cacheDir, "captures").apply { mkdirs() }

    fun dispatch(op: String, argsJson: String): String {
        val args = runCatching {
            if (argsJson.isBlank()) JSONObject() else JSONObject(argsJson)
        }.getOrDefault(JSONObject())

        return when (op) {
            "info" -> opInfo(args)
            "crop" -> opCrop(args)
            "resize" -> opResize(args)
            "find_color" -> opFindColor(args)
            "diff" -> opDiff(args)
            "histogram_sim" -> opHistogramSim(args)
            "draw" -> opDraw(args)
            else -> throw IllegalArgumentException("Unknown img op: $op")
        }.toString()
    }

    private fun decodeDownsampled(path: String, maxDim: Int = 320): Bitmap {
        val f = File(path)
        if (!f.exists()) throw IllegalArgumentException("Image file not found: $path")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        val longest = max(bounds.outWidth, bounds.outHeight)
        while (longest / (sample * 2) >= maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(path, opts)
            ?: throw IllegalStateException("Failed to decode image: $path")
    }

    private fun decodeFull(path: String): Bitmap {
        val f = File(path)
        if (!f.exists()) throw IllegalArgumentException("Image file not found: $path")
        return BitmapFactory.decodeFile(path)
            ?: throw IllegalStateException("Failed to decode image: $path")
    }

    private fun saveJpeg(bmp: Bitmap, outPath: String?, quality: Int = 88, publishToChat: Boolean = true): File {
        val target = if (!outPath.isNullOrBlank()) {
            File(outPath).also { it.parentFile?.mkdirs() }
        } else {
            File(outDir, "img_${System.currentTimeMillis()}.jpg")
        }
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(50, 98), baos)
        val bytes = baos.toByteArray()
        FileOutputStream(target).use { it.write(bytes) }
        if (publishToChat) {
            onImageProduced(Base64.encodeToString(bytes, Base64.NO_WRAP))
        }
        return target
    }

    private fun opInfo(args: JSONObject): JSONObject {
        val path = args.getString("path")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val bmp = decodeDownsampled(path, maxDim = 240)
        return try {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            var sumR = 0.0
            var sumG = 0.0
            var sumB = 0.0
            val luma = DoubleArray(w * h)
            for (i in pixels.indices) {
                val c = pixels[i]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                sumR += r
                sumG += g
                sumB += b
                luma[i] = 0.299 * r + 0.587 * g + 0.114 * b
            }
            val n = pixels.size.coerceAtLeast(1)
            val meanR = sumR / n
            val meanG = sumG / n
            val meanB = sumB / n
            val brightness = (0.299 * meanR + 0.587 * meanG + 0.114 * meanB) / 255.0

            // Laplacian variance for focus / motion-blur sharpness score
            var lapSum = 0.0
            var lapSqSum = 0.0
            var lapN = 0
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val v = 4.0 * luma[row + x] -
                        luma[row + x - 1] - luma[row + x + 1] -
                        luma[row - w + x] - luma[row + w + x]
                    lapSum += v
                    lapSqSum += v * v
                    lapN++
                }
            }
            val sharpness = if (lapN > 0) {
                val mean = lapSum / lapN
                (lapSqSum / lapN) - (mean * mean)
            } else 0.0

            JSONObject()
                .put("path", path)
                .put("width", bounds.outWidth)
                .put("height", bounds.outHeight)
                .put("brightness", r3(brightness))
                .put("sharpness", r1(sharpness))
                .put("mean_r", r1(meanR))
                .put("mean_g", r1(meanG))
                .put("mean_b", r1(meanB))
        } finally {
            bmp.recycle()
        }
    }

    private fun opCrop(args: JSONObject): JSONObject {
        val path = args.getString("path")
        val bmp = decodeFull(path)
        return try {
            val bw = bmp.width
            val bh = bmp.height
            val rawX = args.optDouble("x", 0.0)
            val rawY = args.optDouble("y", 0.0)
            val rawW = args.optDouble("w", 1.0)
            val rawH = args.optDouble("h", 1.0)
            val normalized = rawX <= 1.0 && rawY <= 1.0 && rawW <= 1.0 && rawH <= 1.0
            val x = (if (normalized) (rawX * bw).toInt() else rawX.toInt()).coerceIn(0, bw - 1)
            val y = (if (normalized) (rawY * bh).toInt() else rawY.toInt()).coerceIn(0, bh - 1)
            val w = (if (normalized) (rawW * bw).toInt() else rawW.toInt()).coerceIn(1, bw - x)
            val h = (if (normalized) (rawH * bh).toInt() else rawH.toInt()).coerceIn(1, bh - y)
            val cropped = Bitmap.createBitmap(bmp, x, y, w, h)
            try {
                val saved = saveJpeg(cropped, args.optString("out").takeIf { it.isNotBlank() }, publishToChat = args.optBoolean("show", true))
                JSONObject()
                    .put("path", saved.absolutePath)
                    .put("width", cropped.width)
                    .put("height", cropped.height)
            } finally {
                if (cropped !== bmp) cropped.recycle()
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun opResize(args: JSONObject): JSONObject {
        val path = args.getString("path")
        val maxEdge = args.optInt("max_edge", 640).coerceIn(32, 2048)
        val bmp = decodeFull(path)
        return try {
            val bw = bmp.width
            val bh = bmp.height
            val scale = min(1.0, maxEdge.toDouble() / max(bw, bh).toDouble())
            val tw = args.optInt("width", max(1, (bw * scale).toInt())).coerceIn(16, 2048)
            val th = args.optInt("height", max(1, (bh * scale).toInt())).coerceIn(16, 2048)
            val resized = Bitmap.createScaledBitmap(bmp, tw, th, true)
            try {
                val saved = saveJpeg(resized, args.optString("out").takeIf { it.isNotBlank() }, publishToChat = args.optBoolean("show", false))
                JSONObject()
                    .put("path", saved.absolutePath)
                    .put("width", resized.width)
                    .put("height", resized.height)
            } finally {
                if (resized !== bmp) resized.recycle()
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun opFindColor(args: JSONObject): JSONObject {
        val path = args.getString("path")
        val hMin = args.optDouble("h_min", 0.0).toFloat()
        val hMax = args.optDouble("h_max", 360.0).toFloat()
        val sMin = args.optDouble("s_min", 0.35).toFloat()
        val vMin = args.optDouble("v_min", 0.20).toFloat()
        val vMax = args.optDouble("v_max", 1.0).toFloat()
        val minPixels = args.optInt("min_pixels", 25).coerceAtLeast(1)

        val bmp = decodeDownsampled(path, maxDim = 240)
        return try {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            val hsv = FloatArray(3)
            var count = 0
            var sumX = 0.0
            var sumY = 0.0
            var minX = w
            var maxX = 0
            var minY = h
            var maxY = 0
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    Color.colorToHSV(pixels[row + x], hsv)
                    val hue = hsv[0]
                    val sat = hsv[1]
                    val valB = hsv[2]
                    val hueMatch = if (hMin <= hMax) {
                        hue in hMin..hMax
                    } else {
                        // Wrap-around for red (e.g. h_min=345, h_max=15)
                        hue >= hMin || hue <= hMax
                    }
                    if (hueMatch && sat >= sMin && valB in vMin..vMax) {
                        count++
                        sumX += x
                        sumY += y
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            val found = count >= minPixels
            val ratio = count.toDouble() / (w * h).coerceAtLeast(1)
            val cx = if (count > 0) (sumX / count) / w else 0.5
            val cy = if (count > 0) (sumY / count) / h else 0.5
            val zone = when {
                !found -> "none"
                cx < 0.36 -> "left"
                cx > 0.64 -> "right"
                else -> "center"
            }
            JSONObject().apply {
                put("found", found)
                put("pixel_count", count)
                put("ratio", r4(ratio))
                put("cx", r3(cx))
                put("cy", r3(cy))
                put("zone", zone)
                if (found) {
                    put(
                        "bbox",
                        JSONObject()
                            .put("x", r3(minX.toDouble() / w))
                            .put("y", r3(minY.toDouble() / h))
                            .put("w", r3((maxX - minX + 1).toDouble() / w))
                            .put("h", r3((maxY - minY + 1).toDouble() / h))
                    )
                }
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun opDiff(args: JSONObject): JSONObject {
        val pathA = args.getString("path_a")
        val pathB = args.getString("path_b")
        val threshold = args.optInt("threshold", 28).coerceIn(5, 200)
        val bmpA = decodeDownsampled(pathA, maxDim = 160)
        val bmpB = decodeDownsampled(pathB, maxDim = 160)
        return try {
            val w = min(bmpA.width, bmpB.width)
            val h = min(bmpA.height, bmpB.height)
            val sA = if (bmpA.width == w && bmpA.height == h) bmpA else Bitmap.createScaledBitmap(bmpA, w, h, false)
            val sB = if (bmpB.width == w && bmpB.height == h) bmpB else Bitmap.createScaledBitmap(bmpB, w, h, false)
            try {
                val pA = IntArray(w * h)
                val pB = IntArray(w * h)
                sA.getPixels(pA, 0, w, 0, 0, w, h)
                sB.getPixels(pB, 0, w, 0, 0, w, h)
                var changed = 0
                var sumX = 0.0
                var sumY = 0.0
                for (y in 0 until h) {
                    val row = y * w
                    for (x in 0 until w) {
                        val a = pA[row + x]
                        val b = pB[row + x]
                        val d = (abs(Color.red(a) - Color.red(b)) +
                            abs(Color.green(a) - Color.green(b)) +
                            abs(Color.blue(a) - Color.blue(b))) / 3
                        if (d >= threshold) {
                            changed++
                            sumX += x
                            sumY += y
                        }
                    }
                }
                val ratio = changed.toDouble() / (w * h).coerceAtLeast(1)
                val cx = if (changed > 0) (sumX / changed) / w else 0.5
                val cy = if (changed > 0) (sumY / changed) / h else 0.5
                val zone = when {
                    changed == 0 -> "none"
                    cx < 0.36 -> "left"
                    cx > 0.64 -> "right"
                    else -> "center"
                }
                JSONObject()
                    .put("changed_pixels", changed)
                    .put("changed_ratio", r4(ratio))
                    .put("cx", r3(cx))
                    .put("cy", r3(cy))
                    .put("zone", zone)
            } finally {
                if (sA !== bmpA) sA.recycle()
                if (sB !== bmpB) sB.recycle()
            }
        } finally {
            bmpA.recycle()
            bmpB.recycle()
        }
    }

    private fun opHistogramSim(args: JSONObject): JSONObject {
        val hA = computeHsvHistogram(args.getString("path_a"))
        val hB = computeHsvHistogram(args.getString("path_b"))
        var dot = 0.0
        var nA = 0.0
        var nB = 0.0
        for (i in hA.indices) {
            dot += hA[i] * hB[i]
            nA += hA[i] * hA[i]
            nB += hB[i] * hB[i]
        }
        val sim = if (nA > 0 && nB > 0) dot / (sqrt(nA) * sqrt(nB)) else 0.0
        return JSONObject().put("similarity", r4(sim))
    }

    private fun computeHsvHistogram(path: String): DoubleArray {
        val bmp = decodeDownsampled(path, maxDim = 160)
        return try {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            // 12 hue bins * 4 saturation bins = 48 bins
            val hist = DoubleArray(48)
            val hsv = FloatArray(3)
            for (c in pixels) {
                Color.colorToHSV(c, hsv)
                val hb = ((hsv[0] / 30f).toInt()).coerceIn(0, 11)
                val sb = ((hsv[1] * 4f).toInt()).coerceIn(0, 3)
                hist[hb * 4 + sb] += 1.0
            }
            hist
        } finally {
            bmp.recycle()
        }
    }

    private fun opDraw(args: JSONObject): JSONObject {
        val path = args.optString("path", "").trim()
        val bmp = if (path.isNotEmpty()) {
            decodeFull(path).copy(Bitmap.Config.ARGB_8888, true)
        } else {
            val w = args.optInt("width", 640).coerceIn(64, 1600)
            val h = args.optInt("height", 480).coerceIn(64, 1600)
            val bg = runCatching { Color.parseColor(args.optString("bg", "#0E0E10")) }.getOrDefault(Color.BLACK)
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(bg) }
        }
        return try {
            val canvas = Canvas(bmp)
            val w = bmp.width.toFloat()
            val h = bmp.height.toFloat()
            val shapes = args.optJSONArray("shapes") ?: JSONArray()
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)

            fun toX(v: Double): Float = if (v in 0.0..1.0) (v * w).toFloat() else v.toFloat()
            fun toY(v: Double): Float = if (v in 0.0..1.0) (v * h).toFloat() else v.toFloat()

            for (i in 0 until shapes.length()) {
                val s = shapes.optJSONObject(i) ?: continue
                val type = s.optString("type", "rect")
                val col = runCatching { Color.parseColor(s.optString("color", "#22D3EE")) }.getOrDefault(Color.CYAN)
                paint.color = col
                paint.strokeWidth = s.optDouble("stroke", 3.0).toFloat()
                paint.style = if (s.optBoolean("fill", false)) Paint.Style.FILL else Paint.Style.STROKE

                when (type) {
                    "rect" -> {
                        val x = toX(s.optDouble("x", 0.0))
                        val y = toY(s.optDouble("y", 0.0))
                        val rw = toX(s.optDouble("w", 0.1))
                        val rh = toY(s.optDouble("h", 0.1))
                        canvas.drawRect(RectF(x, y, x + rw, y + rh), paint)
                    }
                    "circle" -> {
                        val cx = toX(s.optDouble("cx", 0.5))
                        val cy = toY(s.optDouble("cy", 0.5))
                        val r = s.optDouble("r", 12.0).toFloat()
                        canvas.drawCircle(cx, cy, r, paint)
                    }
                    "line" -> {
                        canvas.drawLine(
                            toX(s.optDouble("x1", 0.0)),
                            toY(s.optDouble("y1", 0.0)),
                            toX(s.optDouble("x2", 1.0)),
                            toY(s.optDouble("y2", 1.0)),
                            paint,
                        )
                    }
                    "text" -> {
                        paint.style = Paint.Style.FILL
                        paint.textSize = s.optDouble("size", 24.0).toFloat()
                        canvas.drawText(
                            s.optString("text", ""),
                            toX(s.optDouble("x", 0.05)),
                            toY(s.optDouble("y", 0.1)),
                            paint,
                        )
                    }
                }
            }
            val saved = saveJpeg(bmp, args.optString("out").takeIf { it.isNotBlank() }, publishToChat = args.optBoolean("show", true))
            JSONObject()
                .put("path", saved.absolutePath)
                .put("width", bmp.width)
                .put("height", bmp.height)
        } finally {
            bmp.recycle()
        }
    }

    private fun r1(v: Double) = round(v * 10.0) / 10.0
    private fun r3(v: Double) = round(v * 1000.0) / 1000.0
    private fun r4(v: Double) = round(v * 10000.0) / 10000.0
}
