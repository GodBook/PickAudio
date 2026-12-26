package com.pickaudio.ui.theme

import android.graphics.drawable.BitmapDrawable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import coil.Coil
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM-testable hue-bucket ambient color extractor.
 * Ignores transparent, near-achromatic, very dark, and very bright pixels.
 */
internal fun selectAmbientAccentArgb(pixels: IntArray): Int? {
    if (pixels.isEmpty()) return null
    val bucketCount = 24
    val weights = FloatArray(bucketCount)
    val sumR = FloatArray(bucketCount)
    val sumG = FloatArray(bucketCount)
    val sumB = FloatArray(bucketCount)

    for (argb in pixels) {
        val a = (argb ushr 24) and 0xFF
        if (a < 128) continue
        val r = ((argb ushr 16) and 0xFF) / 255f
        val g = ((argb ushr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f

        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val delta = maxC - minC
        val l = (maxC + minC) * 0.5f
        if (l < 0.12f || l > 0.88f) continue
        val s = if (delta == 0f) 0f else delta / (1f - abs(2f * l - 1f))
        if (s < 0.16f) continue

        val h = when {
            delta == 0f -> 0f
            maxC == r -> 60f * (((g - b) / delta) % 6f)
            maxC == g -> 60f * (((b - r) / delta) + 2f)
            else -> 60f * (((r - g) / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }

        val bucket = ((h / 360f) * bucketCount).toInt().coerceIn(0, bucketCount - 1)
        val w = s * (1f - abs(l - 0.5f))
        weights[bucket] += w
        sumR[bucket] += r * w
        sumG[bucket] += g * w
        sumB[bucket] += b * w
    }

    var best = -1
    var bestWeight = 0f
    for (i in 0 until bucketCount) {
        if (weights[i] > bestWeight) {
            bestWeight = weights[i]
            best = i
        }
    }
    if (best < 0 || bestWeight <= 0f) return null
    val r = (sumR[best] / bestWeight * 255f).toInt().coerceIn(0, 255)
    val g = (sumG[best] / bestWeight * 255f).toInt().coerceIn(0, 255)
    val b = (sumB[best] / bestWeight * 255f).toInt().coerceIn(0, 255)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

@Composable
fun rememberCoverAmbientColor(coverUri: String?, fallback: Color): State<Color> {
    val context = LocalContext.current
    var target by remember { mutableStateOf(fallback) }
    LaunchedEffect(coverUri, fallback) {
        if (coverUri.isNullOrBlank()) {
            target = fallback
            return@LaunchedEffect
        }
        val extracted = withContext(Dispatchers.Default) {
            runCatching {
                val request = ImageRequest.Builder(context)
                    .data(coverUri)
                    .size(36)
                    .allowHardware(false)
                    .build()
                val result = Coil.imageLoader(context).execute(request)
                val bitmap = (result.drawable as? BitmapDrawable)?.bitmap ?: return@runCatching null
                val w = bitmap.width
                val h = bitmap.height
                if (w <= 0 || h <= 0) return@runCatching null
                val pixels = IntArray(w * h)
                bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                selectAmbientAccentArgb(pixels)?.let { Color(it) }
            }.getOrNull()
        }
        target = extracted ?: fallback
    }
    return animateColorAsState(
        targetValue = target,
        animationSpec = tween(durationMillis = 550),
        label = "cover_ambient_color"
    )
}
