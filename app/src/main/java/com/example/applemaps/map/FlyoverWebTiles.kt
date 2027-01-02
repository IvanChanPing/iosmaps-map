package com.example.applemaps.map

import android.content.Context
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.os.PowerManager
import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.webkit.WebResourceResponse
import com.iosmaps.rea.BuildConfig
import com.iosmaps.rea.DiagLog
import com.iosmaps.rea.flyover.AppleFlyoverSource
import com.iosmaps.rea.flyover.HwAtlasDecoder
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.concurrent.Semaphore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Deflater

/**
 * Purpose: reuse the phone-direct R3D source in the existing WebView's GL context.
 * Invocation: ConsumerMapController intercepts /__iosmaps/flyover/z/x/y on WebView network threads.
 * Contract: the camera supplies the wanted set before fetching; obsolete preparations stop between stages.
 * Two preparations run concurrently, matching the existing independent viewer's preparation slots.
 * Prepared files retain decoded RGBA/vertex bytes, avoiding repeat HEIC decoding and direct-buffer copies.
 * The disk LRU is 256 MB; preparation holds one atlas plus one row, never a second full pixel array.
 * This transport cache budget is separate from the renderer's 64 MB ready queue and 400 MB GPU budget.
 * Release diagnostics remain disabled by BuildConfig.DEBUG and the existing DiagLog gate.
 * Verification: format/source checks precede GitHub compilation; Android HEIC/UI acceptance is separate.
 *
 * Binary contract (little endian): FLW2 magic, version=3, centre latitude/longitude/ground f64,
 * part/splat/group counts u32, flags=0 u32, GPU byte estimate u64 (56 bytes total).
 * Groups retain six f32 values: concentration, prefactor, first vertex, count, minimum/maximum height.
 * Ground is retained for the shared height datum. Versioned keys prevent reuse of old group-less files;
 * both old and new files remain inside the same bounded disk LRU.
 * Then count/width/height u32 per part and six f32 per group. Each part carries count*20 mesh bytes,
 * then atlas format u32 (0 RGBA, 1 Y+UV), matrix9/yOffset/yScale f32 (48 bytes total), then pixels.
 * Y is w*h R8, UV is ceil(w/2)*ceil(h/2) RG8; RGBA is w*h*4. Splat corners stay16 bytes.
 * Disk files use lossless gzip; the response exposes the unchanged decompressed binary stream.
 * Full-resolution hardware planes and pooled buffer-output codecs reuse the Google donor; software is fallback.
 */
internal class FlyoverWebTiles(context: Context, private val onResources: (String) -> Unit = {}) {
    private val source = AppleFlyoverSource(context.cacheDir) { if (BuildConfig.DEBUG) DiagLog.post(it) }
    private val directory = File(context.cacheDir, "flyover-web-v1").apply { mkdirs() }
    private val slots = Semaphore(2, true)
    private val locks = Array(64) { Any() }
    private val cacheLock = Any()
    private val decoderCleanup = Executors.newSingleThreadExecutor { r -> Thread(r, "flyover-codec-trim").apply { isDaemon = true } }
    private val idlePreparer = Executors.newSingleThreadExecutor { r -> Thread(r, "flyover-idle").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val idleJobs = AtomicReference<Pair<Long, List<String>>?>(null)
    private val idleRunning = AtomicBoolean(false)
    @Volatile private var planGeneration = 0L
    @Volatile private var idleGeneration = -1L
    @Volatile private var idleKey: String? = null
    private val app = context.applicationContext
    private val memory = app.getSystemService(ActivityManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)
    private val warm = LinkedHashMap<String, ByteArray>(16, 0.75f, true)
    private var warmBytes = 0L
    @Volatile private var warmCap = 0L
    @Volatile private var sampledAt = -1L
    private var lastResources = ""
    @Volatile private var wanted: Set<String> = emptySet()
    @Volatile private var closed = false

    /** Purpose/Invocation: reuse the donor's available-RAM/thermal policy without polling the UI thread.
     * Contract: sample on bridge plans at most every2s; compressed warm copies are capped at128MB and4%available.
     * GPU cap is min400MB/4%total; pressure clears warm copies and trims idle codecs asynchronously.
     * Verification: resource arithmetic/source lifecycle checks and GitHub build; device pressure acceptance separate. */
    private val trimCallback = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) { if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) pressure() }
        override fun onLowMemory() = pressure()
        override fun onConfigurationChanged(newConfig: Configuration) {}
    }
    init { app.registerComponentCallbacks(trimCallback) }

    @Synchronized private fun pressure() {
        if (closed) return
        synchronized(warm) { warm.clear(); warmBytes = 0 }
        planGeneration++; idleKey = null; idleJobs.set(null)
        warmCap = 0; sampledAt = -1; lastResources = ""
        decoderCleanup.execute { HwAtlasDecoder.trimIdle() }
        onResources(JSONObject().put("gpu", 64_000_000L).put("ready", 4_000_000L).put("requests", 2).put("preload", 0).toString())
    }

    private fun sampleResources() {
        val now = SystemClock.elapsedRealtime()
        if (sampledAt >= 0 && now - sampledAt < 2000) return
        sampledAt = now
        val info = ActivityManager.MemoryInfo(); memory?.getMemoryInfo(info)
        warmCap = if (info.lowMemory) 0 else minOf(128_000_000L, info.availMem / 100 * 4)
        synchronized(warm) { trimWarm(0) }
        val hot = (power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_MODERATE
        val gpu = if (info.totalMem > 0) minOf(400_000_000L, info.totalMem / 100 * 4) else 400_000_000L
        val data = JSONObject().put("gpu", gpu).put("ready", if (info.lowMemory) 4_000_000L else 64_000_000L)
            .put("requests", if (hot || info.lowMemory) 2 else 6).put("preload", if (hot || info.lowMemory) 0 else 48).toString()
        if (data != lastResources) { lastResources = data; onResources(data) }
    }

    private fun trimWarm(incoming: Long) {
        val entries = warm.entries.iterator()
        while (warmBytes + incoming > warmCap && entries.hasNext()) {
            val entry = entries.next(); warmBytes -= entry.value.size; entries.remove()
        }
    }

    /** Purpose/Invocation: retain compressed prepared bytes after a successful disk preparation/cache hit.
     * Contract: no duplicate decoded atlas/vertex heap; entries above8MB stay disk-only, copies made off UI.
     * Pause/pressure drops this tier; returned streams own independent cursors over immutable bytes.
     * Verification: real prepared-stream byte equality; native heap/device pressure separate. */
    private fun remember(file: File) = synchronized(warm) {
        if (closed || warm.containsKey(file.name)) return@synchronized
        val size = file.length()
        if (size <= 0 || size > minOf(8_000_000L, warmCap)) return@synchronized
        trimWarm(size)
        val bytes = file.readBytes(); warm[file.name] = bytes; warmBytes += bytes.size
    }

    /** Purpose: reject obsolete decode results without cancelling useful raw-body caching.
     * Invocation: the JS scheduler publishes its current visible/ancestor/preload keys.
     * Contract: immutable set publication; no network, bitmap or GL work on this bridge entry point.
     * Verification: source review; real camera/request ordering checked with the integrated app. */
    @Synchronized fun updatePlan(raw: String) {
        if (closed) return
        sampleResources()
        planGeneration++; idleKey = null; idleJobs.set(null)
        val keys = JSONArray(raw)
        wanted = buildSet {
            for (i in 0 until keys.length()) {
                val value = keys.getString(i)
                if (parseKey(value) != null) add(value)
            }
        }
    }

    /** Purpose/Invocation: when WebGL reports no queued loads/uploads, prepare its bounded next-view set to disk.
     * Contract: one low-priority worker and one replaceable latest plan; a camera change/pressure/pause invalidates it.
     * Reuse response/writeTile and their cancellation gates; do not retain idle results in warm RAM or upload to GPU.
     * Verification: generation/queue source checks and real cache preparation; device idle timing separate. */
    @Synchronized fun prepareIdle(raw: String) {
        if (closed || wanted.isEmpty()) return
        val keys = JSONArray(raw)
        val list = (0 until minOf(keys.length(), 96)).map { keys.getString(it) }
            .filter { parseKey(it) != null && it !in wanted }.distinct()
        idleJobs.set(planGeneration to list); startIdle()
    }

    @Synchronized private fun startIdle() {
        if (closed || !idleRunning.compareAndSet(false, true)) return
        idlePreparer.execute {
            try {
                while (!closed) {
                    val (generation, keys) = idleJobs.getAndSet(null) ?: break
                    for (key in keys) {
                        if (closed || generation != planGeneration) break
                        if (File(directory, key.replace('/', '_') + "_atlas3.gz").isFile) continue
                        synchronized(this) {
                            if (generation == planGeneration && !closed) { idleGeneration = generation; idleKey = key }
                        }
                        if (!wantedNow(key)) continue
                        try { response(Uri.parse("https://maps.apple.com/__iosmaps/flyover/$key")).data?.close() }
                        finally { if (idleGeneration == generation) idleKey = null }
                    }
                }
            } finally {
                idleRunning.set(false)
                if (!closed && idleJobs.get() != null) startIdle()
            }
        }
    }

    /** Purpose/Invocation: pause/teardown release idle decoder resources away from the UI thread.
     * Contract: active decodes finish safely and trim in their worker finally; no codec is released while busy.
     * Verification: donor pool locking reviewed; GitHub compile and device lifecycle checks are separate. */
    @Synchronized fun pause() {
        wanted = emptySet(); synchronized(warm) { warm.clear(); warmBytes = 0 }
        planGeneration++; idleKey = null; idleJobs.set(null)
        if (!closed) decoderCleanup.execute { HwAtlasDecoder.trimIdle() }
    }
    @Synchronized fun close() {
        if (closed) return
        closed = true; wanted = emptySet(); source.shutdown()
        planGeneration++; idleKey = null; idleJobs.set(null); idlePreparer.shutdownNow()
        app.unregisterComponentCallbacks(trimCallback)
        synchronized(warm) { warm.clear(); warmBytes = 0 }
        decoderCleanup.execute { HwAtlasDecoder.trimIdle() }; decoderCleanup.shutdown()
    }

    /** Purpose: serve a prepared stream without duplicating its byte array on the Java heap.
     * Invocation: WebView shouldInterceptRequest, off the UI thread.
     * Contract: 204 means proven empty, 409 means obsolete, 503 means a retryable load/decode failure.
     * Header/body resources are owned by the returned stream; close deletes an oversized uncached file.
     * Verification: binary/header checks and GitHub compile; physical WebView streaming pending. */
    fun response(uri: Uri): WebResourceResponse {
        val key = uri.path.orEmpty().removePrefix("/__iosmaps/flyover/")
        val coordinates = parseKey(key) ?: return status(400, "Bad Request")
        val started = System.nanoTime()
        try {
            checkWanted(key)
            synchronized(locks[(key.hashCode() and Int.MAX_VALUE) % locks.size]) {
                checkWanted(key)
                val cached = File(directory, key.replace('/', '_') + "_atlas3.gz")
                if (cached.isFile) {
                    cached.setLastModified(System.currentTimeMillis())
                    remember(cached)
                    try { return stream(cached, false, true) }
                    catch (_: IOException) {
                        cached.delete()
                        synchronized(warm) { warm.remove(cached.name)?.let { warmBytes -= it.size } }
                    }
                }
                slots.acquire()
                try {
                    checkWanted(key)
                    val tile = source.loadTile(coordinates[0], coordinates[1], coordinates[2]) {
                        wantedNow(key) && !Thread.currentThread().isInterrupted
                    }
                        ?: return status(204, "No Content")
                    checkWanted(key)
                    val temporary = File.createTempFile("prepared-", ".tmp", directory)
                    try {
                        writeTile(temporary, key, tile)
                        checkWanted(key)
                        val uncached = temporary.length() > PREPARED_DISK_BYTES
                        val file = if (uncached) temporary else {
                            if (!temporary.renameTo(cached)) throw IOException("Prepared tile publication failed")
                            cached
                        }
                        if (!uncached && key != idleKey) remember(file)
                        val result = stream(file, uncached)
                        trim(file)
                        if (BuildConfig.DEBUG) DiagLog.post("flyover prepare key=$key bytes=${file.length()} ms=${(System.nanoTime() - started) / 1_000_000}")
                        return result
                    } catch (error: Exception) {
                        temporary.delete()
                        throw error
                    }
                } finally { slots.release(); if (closed || wanted.isEmpty()) HwAtlasDecoder.trimIdle() }
            }
        } catch (_: CancellationException) {
            return status(409, "Obsolete")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return status(409, "Interrupted")
        } catch (error: Exception) {
            if (BuildConfig.DEBUG) DiagLog.post("flyover prepare failed key=$key ${error.javaClass.simpleName}")
            return status(503, "Unavailable")
        }
    }

    private fun parseKey(key: String): IntArray? {
        val fields = key.split('/')
        if (fields.size != 3) return null
        val z = fields[0].toIntOrNull() ?: return null
        val x = fields[1].toIntOrNull() ?: return null
        val y = fields[2].toIntOrNull() ?: return null
        if (z !in 13..20 || x !in 0 until (1 shl z) || y !in 0 until (1 shl z)) return null
        return intArrayOf(z, x, y)
    }

    private fun wantedNow(key: String) = !closed && (key in wanted || (key == idleKey && idleGeneration == planGeneration))

    private fun checkWanted(key: String) {
        if (!wantedNow(key) || Thread.currentThread().isInterrupted) throw CancellationException()
    }

    private fun status(code: Int, reason: String) = WebResourceResponse(
        "application/octet-stream", null, code, reason, RESPONSE_HEADERS, ByteArrayInputStream(ByteArray(0)),
    )

    private fun stream(file: File, deleteOnClose: Boolean, cacheHit: Boolean = false): WebResourceResponse {
        val cached = synchronized(warm) { warm[file.name] }
        val raw = cached?.let { ByteArrayInputStream(it) } ?: FileInputStream(file)
        val decoded = try { GZIPInputStream(raw) } catch (error: IOException) { raw.close(); throw error }
        val input = object : FilterInputStream(decoded) {
            override fun close() {
                try { super.close() } finally { if (deleteOnClose) file.delete() }
            }
        }
        return WebResourceResponse("application/octet-stream", null, 200, "OK",
            RESPONSE_HEADERS + ("X-Flyover-Prepared" to if (cacheHit) "hit" else "miss"), input)
    }

    private fun trim(current: File) = synchronized(cacheLock) {
        val files = directory.listFiles { f -> f.extension == "bin" || f.extension == "gz" }.orEmpty().sortedBy { it.lastModified() }
        var bytes = files.sumOf { it.length() }
        for (file in files) {
            if (bytes <= PREPARED_DISK_BYTES) break
            if (file == current) continue
            val length = file.length()
            if (file.delete()) bytes -= length
        }
    }

    /** Purpose: prepare the exact donor geometry and decoded atlas once for repeated GPU residency.
     * Invocation: response after raw decode, holding one preparation slot.
     * Contract: pooled hardware HEVC outputs full-resolution tight Y/UV planes; use the donor's measured
     * BT.601 limited-range conversion. Buffer output only: do not activate the donor's crash-guarded Surface route.
     * If unavailable, getPixels supplies non-premultiplied RGBA. No resized or lower-precision atlas.
     * Preserve donor UV orientation and tree-layer alpha/range metadata; recycle each bitmap in finally.
     * Visual: grouped tree splats retain donor shading and sorting, including shared ground.
     * Verification: FLW2 real-tile loader/shader checks and GitHub compilation; phone pixels separate. */
    private fun writeTile(file: File, key: String, tile: AppleFlyoverSource.Tile) {
        if (!tile.ground.isFinite()) throw IOException("Invalid Flyover ground datum")
        val dimensions = tile.parts.map { part ->
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true; inScaled = false }
            BitmapFactory.decodeByteArray(part.heic, 0, part.heic.size, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) throw IOException("Invalid HEIC dimensions")
            if (part.verts.size.toLong() != part.count * 5L) throw IOException("Invalid mesh vertex count")
            options.outWidth to options.outHeight
        }
        if (tile.splats.size.toLong() != tile.splatVerts * 16L || tile.splatVerts % 3 != 0) throw IOException("Invalid splat vertex count")
        if (tile.splatGroups.size % 6 != 0) throw IOException("Invalid splat groups")
        var next = 0
        for (i in tile.splatGroups.indices step 6) {
            val g = tile.splatGroups
            if (!g[i].isFinite() || g[i] <= 0f || !g[i + 1].isFinite() || g[i + 1] <= 0f ||
                g[i + 2] != next.toFloat() || !g[i + 3].isFinite() || g[i + 3] <= 0f ||
                g[i + 3] % 3f != 0f || g[i + 3] > tile.splatVerts - next ||
                !g[i + 4].isFinite() || !g[i + 5].isFinite() || g[i + 4] > g[i + 5])
                throw IOException("Invalid splat group range")
            next += g[i + 3].toInt()
        }
        if (next != tile.splatVerts) throw IOException("Incomplete splat groups")
        var gpuBytes = tile.splats.size.toLong() + tile.splatVerts * 8L
        tile.parts.forEachIndexed { index, part ->
            gpuBytes += part.count * 20L
            var (width, height) = dimensions[index]
            while (true) {
                gpuBytes += width.toLong() * height * 4
                if (width == 1 && height == 1) break
                width = maxOf(1, width / 2); height = maxOf(1, height / 2)
            }
        }
        val header = ByteBuffer.allocate(56 + tile.parts.size * 12 + tile.splatGroups.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(0x32574c46).putInt(3).putDouble(tile.centreLat).putDouble(tile.centreLon).putDouble(tile.ground)
            .putInt(tile.parts.size).putInt(tile.splatVerts).putInt(tile.splatGroups.size / 6).putInt(0).putLong(gpuBytes)
        tile.parts.forEachIndexed { index, part ->
            header.putInt(part.count).putInt(dimensions[index].first).putInt(dimensions[index].second)
        }
        for (value in tile.splatGroups) header.putFloat(value)
        val compressed = object : GZIPOutputStream(file.outputStream(), 65_536) {
            init { def.setLevel(Deflater.BEST_SPEED) }
        }
        BufferedOutputStream(compressed, 65_536).use { output ->
            output.write(header.array())
            tile.parts.forEachIndexed { index, part ->
                checkWanted(key)
                writeVertices(output, part.verts)
                val hw = try { HwAtlasDecoder.decode(part.heic, want = 2, copyMode = 1, poolMax = 3, surface = false) }
                    catch (error: Exception) { if (BuildConfig.DEBUG) DiagLog.post("flyover hardware fallback ${error.javaClass.simpleName}"); null }
                checkWanted(key)
                val (width, height) = dimensions[index]
                if (hw != null && hw.w == width && hw.h == height) {
                    val (matrix, range) = HwAtlasDecoder.matrix(false, 0)
                    val atlas = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).putInt(1)
                    matrix.forEach { atlas.putFloat(it) }; range.forEach { atlas.putFloat(it) }
                    output.write(atlas.array())
                    writePlane(output, hw.y, Math.multiplyExact(width, height), key)
                    writePlane(output, hw.uv, Math.multiplyExact((width + 1) / 2, (height + 1) / 2) * 2, key)
                    return@forEachIndexed
                }
                output.write(ByteArray(48)) // format0; RGBA ignores the conversion matrix.
                val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false }
                val bitmap = BitmapFactory.decodeByteArray(part.heic, 0, part.heic.size, options)
                    ?: throw IOException("HEIC atlas decode failed")
                try {
                    if (bitmap.width != width || bitmap.height != height) throw IOException("HEIC dimensions changed")
                    val pixels = IntArray(width)
                    val row = ByteArray(Math.multiplyExact(width, 4))
                    for (y in 0 until height) {
                        checkWanted(key)
                        bitmap.getPixels(pixels, 0, width, 0, y, width, 1)
                        for (x in pixels.indices) {
                            val color = pixels[x]; val offset = x * 4
                            row[offset] = (color ushr 16).toByte(); row[offset + 1] = (color ushr 8).toByte()
                            row[offset + 2] = color.toByte(); row[offset + 3] = (color ushr 24).toByte()
                        }
                        output.write(row)
                    }
                } finally { bitmap.recycle() }
            }
            checkWanted(key)
            output.write(tile.splats)
        }
    }

    /** Purpose/Invocation: serialize the donor's tight hardware plane without a second full-size heap copy.
     * Contract: exact validated length, bounded chunks and current-demand checks; caller retains plane ownership.
     * Verification: version3 reader byte counts plus actual atlas checks; hardware device execution separate. */
    private fun writePlane(output: OutputStream, plane: ByteBuffer, bytes: Int, key: String) {
        val input = plane.duplicate()
        if (bytes < 0 || input.remaining() != bytes) throw IOException("Invalid hardware plane length")
        val chunk = ByteArray(minOf(bytes, 65_536))
        while (input.hasRemaining()) {
            checkWanted(key)
            val n = minOf(input.remaining(), chunk.size); input.get(chunk, 0, n); output.write(chunk, 0, n)
        }
    }

    private fun writeVertices(output: OutputStream, vertices: FloatArray) {
        val bytes = ByteBuffer.allocate(65_536).order(ByteOrder.LITTLE_ENDIAN)
        for (vertex in vertices) {
            if (bytes.remaining() < 4) { output.write(bytes.array(), 0, bytes.position()); bytes.clear() }
            bytes.putFloat(vertex)
        }
        if (bytes.position() > 0) output.write(bytes.array(), 0, bytes.position())
    }

    companion object {
        // Four times the donor's 64 MB decoded cache, on disk instead of retained bitmap/direct-buffer heap.
        private const val PREPARED_DISK_BYTES = 256_000_000L
        private val RESPONSE_HEADERS = mapOf("Cache-Control" to "no-store", "Access-Control-Allow-Origin" to "*")
    }
}
