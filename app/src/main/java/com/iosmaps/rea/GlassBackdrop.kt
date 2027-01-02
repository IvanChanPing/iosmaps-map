package com.iosmaps.rea

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlin.concurrent.thread

/**
 * GlassBackdrop — real blur behind the glass panels (user 2026-11-30: "glass but make the transparent stuff blur").
 *
 * Purpose: whenever the camera settles, MainActivity captures the donor WebView; this object shrinks it to
 * 1/[DOWNSCALE] and box-blurs it on a worker thread, and every Modifier.glass surface draws its own slice of
 * that blurred picture under its translucent white body (IosChrome.glass).
 * Invocation: settled Apple camera events. Contract: one worker snapshot at a time; coordinate type is
 * renderer-neutral. The last image remains while moving; this fork refreshes it on settling.
 * Visual: native frosted panels; WebGL bitmap contents and motion alignment are device-unverified.
 * Tunables: [DOWNSCALE], [BLUR_RADIUS], [BLUR_PASSES]; panel fill = ChromeGlass.blurFill.
 * Verification: source/parser only. Logs use the existing bounded auto-upload DiagLog.
 */
object GlassBackdrop {
    // lighter frost (user 2026-11-30 "the blur makes it opaque"): 1/4 scale, 2 passes of radius 3 ≈ 15 px blur
    const val DOWNSCALE = 4
    private const val BLUR_RADIUS = 3
    private const val BLUR_PASSES = 2

    /** Blurred map picture at 1/[DOWNSCALE] scale; null until the first snapshot. */
    var image by mutableStateOf<ImageBitmap?>(null); private set
    /** Window position (px) of the map's top-left corner when [image] was taken. */
    var mapOrigin by mutableStateOf(Offset.Zero); private set
    /** True once a picture exists (kept true while the camera moves). */
    var shown by mutableStateOf(false); private set
    /** Camera the current [image] was taken at (centre + zoom), using a renderer-neutral coordinate. */
    var snapTarget: com.example.applemaps.map.MapCoordinate? = null; private set
    var snapZoom = 0f; private set
    /** Where the snapshot's centre now sits relative to the map centre (px), and the zoom scale since the snapshot. */
    var shift by mutableStateOf(Offset.Zero); private set
    var zoomScale by mutableStateOf(1f); private set
    /** One snapshot at a time; MainActivity requests the next as soon as this one is processed. */
    @Volatile var snapshotInFlight = false
    var onImage: () -> Unit = {}
    private var gen = 0
    private var logCount = 0
    private val main = Handler(Looper.getMainLooper())

    fun setTransform(s: Offset, k: Float) { shift = s; zoomScale = k }

    /** Purpose: blur a fresh WebView bitmap on a worker. Invocation: MainActivity.snapshotGlass.
     * Contract: caller supplies window origin and actual camera; generation rejects superseded results.
     * Verification: syntax/static only; bitmap contents require real-device inspection. */
    fun update(snapshot: Bitmap, origin: Offset, target: com.example.applemaps.map.MapCoordinate, zoom: Float) {
        val g = ++gen
        thread(name = "GlassBlur") {
            val t0 = System.currentTimeMillis()
            val w = (snapshot.width / DOWNSCALE).coerceAtLeast(1); val h = (snapshot.height / DOWNSCALE).coerceAtLeast(1)
            val soft = if (snapshot.config == Bitmap.Config.HARDWARE) snapshot.copy(Bitmap.Config.ARGB_8888, false) else snapshot
            val small = Bitmap.createScaledBitmap(soft, w, h, true)
            val px = IntArray(w * h); small.getPixels(px, 0, w, 0, 0, w, h)
            repeat(BLUR_PASSES) { boxBlur(px, w, h, BLUR_RADIUS) }
            val out = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
            main.post {
                snapshotInFlight = false
                if (g != gen) return@post
                image = out.asImageBitmap(); mapOrigin = origin; shown = true
                snapTarget = target; snapZoom = zoom; onImage()
                if (++logCount % 30 == 1) DiagLog.post("glass backdrop #$logCount ${w}x$h in ${System.currentTimeMillis() - t0} ms") // throttled: snapshots run back to back while moving
            }
        }
    }

    /** Separable box blur (horizontal then vertical), in place, ARGB channels. */
    private fun boxBlur(px: IntArray, w: Int, h: Int, r: Int) {
        val tmp = IntArray(px.size)
        fun pass(src: IntArray, dst: IntArray, len: Int, lines: Int, step: Int, lineStep: Int) {
            val div = 2 * r + 1
            for (l in 0 until lines) {
                var a = 0; var rr = 0; var gg = 0; var bb = 0
                val base = l * lineStep
                for (i in -r..r) {
                    val c = src[base + i.coerceIn(0, len - 1) * step]
                    a += c ushr 24; rr += (c shr 16) and 255; gg += (c shr 8) and 255; bb += c and 255
                }
                for (i in 0 until len) {
                    dst[base + i * step] = ((a / div) shl 24) or ((rr / div) shl 16) or ((gg / div) shl 8) or (bb / div)
                    val out = src[base + (i - r).coerceIn(0, len - 1) * step]
                    val inn = src[base + (i + r + 1).coerceIn(0, len - 1) * step]
                    a += (inn ushr 24) - (out ushr 24)
                    rr += ((inn shr 16) and 255) - ((out shr 16) and 255)
                    gg += ((inn shr 8) and 255) - ((out shr 8) and 255)
                    bb += (inn and 255) - (out and 255)
                }
            }
        }
        pass(px, tmp, w, h, 1, w)   // rows
        pass(tmp, px, h, w, w, 1)   // columns
    }
}
