package com.iosmaps.rea.flyover

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sinh
import kotlin.math.sqrt

/**
 * AppleFlyoverSource — the phone talks to Apple directly for Flyover tiles (no box relay; user 2026-12-01).
 *
 * WHAT: for one Web-Mercator tile (z13..z20) returns everything Apple has there, ready for GL: the textured mesh of
 * EVERY height layer (east/north/height-above-ground + u/v per corner, plus the layer's HEIC atlas bytes) and the
 * vegetation "triangle splats" (3 corners, RGBA). Pure JVM (java.net + javax.crypto + R3dCodec), so the box can run
 * the exact same code against Apple in a JVM test.
 *
 * HOW (ported from the verified box tools; each step cites its source):
 *  1. Manifest: GET gspe35 geo_manifest (fetch_tile.py MAN); protobuf key 242 = access token, key 18 = tilesets
 *     (key 24 style, key 10 base URL, key 42 -> key 8 version; last key-42 wins like the Python dict). Refreshed /20 min.
 *  2. Signing (fetch_tile_cdn.sign_url): key = SHA-256("4cjLaD4jGRwlQ9U" + token + nonce16); plaintext = rawPath?query +
 *     expiry + nonce; AES-256-CBC, zero IV, PKCS7; accessKey = expiry_nonce_base64, percent-encoded (safe: A-Za-z0-9_.-~).
 *  3. Height layers (nmt3325 web_streaming.expand_heights): style-100 z13 C3MM index -> z17 cells (lx, ly, h17);
 *     z >= 17: h = f*h17 + c (f = 2^(z-17)); z < 17: {0} + h17 >> (17-z) of covered cells. Probed 2026-12-01: Empire
 *     State z20 = h0..h14, z13..z16 = h0 only. All candidates fetched in parallel; 200-empty/204/404 = nothing there.
 *  4. Decode each layer (R3dCodec), local -> ECEF (t + R p) -> WGS84, with no Google-specific offset, metres
 *     from the tile centre, heights above ONE tile ground (2nd percentile of the lowest layer's mesh, numpy-linear).
 *  5. Splat colour = pack_material20: R,G,B,A = attr1,attr2,attr3,attr0 * 255 truncated (non-finite -> 0); A = 0 dropped.
 * Raw Apple bodies are cached on disk (cacheDir/flyover-r3d) so a tile seen once never re-downloads.
 * Status: JVM-tested on the box vs the Python decoder (see journal); on-device UNVERIFIED until the user tests.
 */
class AppleFlyoverSource(private val cacheDir: File, private val log: (String) -> Unit) {

    class Part(val verts: FloatArray, val count: Int, val heic: ByteArray)
    /** Purpose: carry every splat height layer without a shader uniform-array cap.
     * Invocation: FlyoverWebTiles writes this into the versioned WebView stream after source.loadTile.
     * Contract: splats retain 16-byte xyz/RGBA corners; groups are six floats each:
     * c, rounded alphaPreFactor, firstVert, vertCount, zMin and zMax relative to ground.
     * Verification: current v1490 shading layout was read; WebView/device render remains unverified. */
    class Tile(val centreLat: Double, val centreLon: Double, val parts: List<Part>, val splats: ByteArray, val splatVerts: Int,
               val splatGroups: FloatArray, val ground: Double, val heights: List<Int>, val layers: List<Int>)
    private class Layer(val geo: DoubleArray, val mesh: R3dCodec.Mesh?, val heic: List<ByteArray>,
                        val soup: R3dCodec.Soup, val shading: FloatArray?)

    private val rng = SecureRandom()
    private val fetchPool = Executors.newFixedThreadPool(16) { r -> Thread(r, "flyover-apple").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private val indexCache = ConcurrentHashMap<Long, IntArray>()
    private val emptyMemo = ConcurrentHashMap<String, Long>()
    private val rawWrites = AtomicInteger()
    private val rawCacheLock = Any()
    @Volatile private var manifestAt = 0L
    @Volatile private var styles: Map<Int, Pair<String, Long>> = emptyMap()
    @Volatile private var token = ""
    private val rawDir = File(cacheDir, "flyover-r3d").apply { mkdirs() }

    /** Purpose/Invocation: renderer teardown cancels this source's own requests and releases pooled connections.
     * Contract: the HTTP client is never shared with another feature; no app-global networking is shut down.
     * Verification: owner/caller lifecycle review and GitHub compilation. */
    fun shutdown() {
        fetchPool.shutdownNow(); client.dispatcher.cancelAll(); client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    // ---------------- manifest + signing ----------------
    private fun pbFields(b: ByteArray): List<Pair<Int, Any>> {
        val out = ArrayList<Pair<Int, Any>>(); var i = 0
        fun varint(): Long { var v = 0L; var s = 0; while (true) { val c = b[i++].toInt() and 0xff; v = v or ((c and 127).toLong() shl s); s += 7; if (c < 128) return v } }
        while (i < b.size) {
            val tag = varint().toInt()
            when (tag and 7) {
                0 -> out.add(tag to varint())
                2 -> { val n = varint().toInt(); out.add(tag to b.copyOfRange(i, i + n)); i += n }
                1 -> i += 8
                5 -> i += 4
                else -> throw IOException("protobuf wire ${tag and 7}")
            }
        }
        return out
    }

    @Synchronized private fun manifest() {
        if (System.currentTimeMillis() - manifestAt < 20 * 60_000L && styles.isNotEmpty()) return
        val body = http(MANIFEST_URL) ?: throw IOException("empty manifest")
        val entries = pbFields(body)
        token = String(entries.first { it.first == 242 }.second as ByteArray, Charsets.US_ASCII)
        val m = HashMap<Int, Pair<String, Long>>()
        for ((t, v) in entries) {
            if (t != 18) continue
            val d = HashMap<Int, Any>(); for ((k, x) in pbFields(v as ByteArray)) d[k] = x
            val style = (d[24] as? Long)?.toInt() ?: continue
            if (style != 98 && style != 100) continue
            val ver = pbFields(d[42] as ByteArray).associate { it.first to it.second }[8] as Long
            m[style] = String(d[10] as ByteArray, Charsets.US_ASCII) to ver
        }
        if (98 !in m || 100 !in m) throw IOException("manifest lacks style 98/100")
        styles = m; manifestAt = System.currentTimeMillis()
        log("manifest ok style98 v=${m[98]!!.second} style100 v=${m[100]!!.second}")
    }

    private fun sign(url: String): String {
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val nonce = String(CharArray(16) { alphabet[rng.nextInt(alphabet.length)] })
        val expiry = System.currentTimeMillis() / 1000 + 4200
        val u = URI(url)
        val signed = u.rawPath + (if (u.rawQuery != null) "?" + u.rawQuery else "")
        val key = MessageDigest.getInstance("SHA-256").digest((SALT + token + nonce).toByteArray(Charsets.US_ASCII))
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
        val enc = c.doFinal((signed + expiry + nonce).toByteArray(Charsets.US_ASCII))
        val access = "${expiry}_${nonce}_" + Base64.getEncoder().encodeToString(enc)
        val sb = StringBuilder()
        for (ch in access) if (ch.isLetterOrDigit() && ch.code < 128 || ch in "_.-~") sb.append(ch) else sb.append('%').append(String.format("%02X", ch.code))
        return url + (if (u.rawQuery != null) "&" else "?") + "accessKey=" + sb
    }

    private fun tileUrl(style: Int, z: Int, x: Int, y: Int, h: Int): String {
        val (base, ver) = styles[style]!!
        return base + (if ('?' in base) "&" else "?") + "style=$style&v=$ver&region=0&z=$z&x=$x&y=$y&h=$h"
    }

    /** Purpose: reuse the Google donor's shared HTTP/2-capable client across all height slices.
     * Invocation: manifest and signed Apple tile requests, away from the UI thread.
     * Contract: retain bounded retry/timeouts and close every response; null only for204/404.
     * Verification: actual Apple source probe and GitHub compilation; phone timing separate. */
    private fun http(url: String): ByteArray? {
        var last: Exception? = null
        for (attempt in 0 until 3) {
            try {
                client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    val code = response.code
                    if (code == 204 || code == 404) return null
                    if (code != 200) throw IOException("HTTP $code")
                    val body = response.body?.bytes() ?: ByteArray(0)
                    return if (body.size >= 2 && body[0] == 0x1f.toByte() && body[1] == 0x8b.toByte()) GZIPInputStream(ByteArrayInputStream(body)).use { it.readBytes() } else body
                }
            } catch (e: IOException) { last = e; if (attempt < 2) Thread.sleep(500L * (attempt + 1)) }
        }
        throw last ?: IOException("request failed")
    }

    /** One Apple tile body (disk cached); empty array = Apple has nothing at this (z,x,y,h). */
    fun appleTile(style: Int, z: Int, x: Int, y: Int, h: Int): ByteArray {
        val name = "s${style}_${z}_${x}_${y}_$h"
        val now = System.currentTimeMillis()
        emptyMemo[name]?.let { if (now - it < 600_000L) return ByteArray(0) else emptyMemo.remove(name, it) }
        val f = File(rawDir, "$name.bin")
        if (f.exists()) { f.setLastModified(now); return f.readBytes() }
        manifest()
        val body = http(sign(tileUrl(style, z, x, y, h)))
        if (body == null || body.isEmpty()) {
            if (emptyMemo.size >= 4096) emptyMemo.entries.minByOrNull { it.value }?.let { emptyMemo.remove(it.key, it.value) }
            emptyMemo[name] = now; return ByteArray(0)
        }
        // A recreated WebView can finish the same raw request as its old owner. Use a private staging file
        // so concurrent complete bodies cannot truncate each other's cache entry; publish within rawDir.
        val tmp = File.createTempFile("$name-", ".tmp", rawDir)
        try {
            tmp.writeBytes(body)
            if (!tmp.renameTo(f)) throw IOException("Raw tile cache publication failed")
        } finally { tmp.delete() }
        if (rawWrites.incrementAndGet() % 32 == 0) trimRawCache(f)
        return body
    }

    /** Purpose/Invocation: bound raw Apple retention with the donor's200MB LRU policy after32 writes.
     * Contract: completed bodies only; retain the just-written file and atomically published inputs.
     * Empty replies expire after10min in bounded RAM instead of becoming permanent cache holes.
     * Verification: cache-hit source tests and scoped size/accounting review; no atlas quality change. */
    private fun trimRawCache(current: File) = synchronized(rawCacheLock) {
        val files = rawDir.listFiles { f -> f.extension == "bin" }.orEmpty().sortedBy { it.lastModified() }
        var bytes = files.sumOf { it.length() }
        if (bytes <= 200_000_000L) return@synchronized
        for (file in files) {
            if (bytes <= 160_000_000L) break
            if (file == current) continue
            val size = file.length(); if (file.delete()) bytes -= size
        }
    }

    // ---------------- height layers ----------------
    fun heightCandidates(z: Int, x: Int, y: Int): List<Int> {
        val ix = x shr (z - 13); val iy = y shr (z - 13)
        val key = (ix.toLong() shl 32) or iy.toLong()
        val cells = indexCache[key] ?: run {
            val body = appleTile(100, 13, ix, iy, 0)
            if (body.isEmpty()) throw IOException("no height index for 13/$ix/$iy")
            R3dCodec.heightCells(body, ix, iy).also { indexCache[key] = it }
        }
        val out = sortedSetOf<Int>()
        if (z >= 17) {
            val f = 1 shl (z - 17)
            val lx = (x / f) % 16; val ly = 15 - (y / f) % 16
            for (c in cells) if ((c ushr 16) == lx && ((c ushr 8) and 255) == ly) for (k in 0 until f) out.add(f * (c and 255) + k)
        } else {
            val span = 1 shl (17 - z)
            val x0 = (x * span) % 16; val y0 = (y * span) % 16
            out.add(0)
            for (c in cells) {
                val cx = c ushr 16; val cy = (c ushr 8) and 255
                if (cx >= x0 && cx < x0 + span && 15 - cy >= y0 && 15 - cy < y0 + span) out.add((c and 255) shr (17 - z))
            }
        }
        return out.toList()
    }

    // ---------------- whole tile ----------------
    /** Purpose: retain completed downloads but skip obsolete R3D decode, as in the Google loader.
     * Invocation: FlyoverWebTiles supplies current camera demand on a network thread.
     * Contract: null means proven empty; cancellation is distinct and never cached as empty.
     * Check demand after download and between layers; a default keeps standalone decoder callers valid.
     * Verification: real cached Apple input with cancelled/current demand; Android compiled on GitHub. */
    fun loadTile(z: Int, x: Int, y: Int, wanted: () -> Boolean = { true }): Tile? {
        val hs = heightCandidates(z, x, y)
        val bodies = hs.map { h -> fetchPool.submit<Pair<Int, ByteArray>> { h to appleTile(98, z, x, y, h) } }.map { it.get() }
        if (!wanted()) throw java.util.concurrent.CancellationException("Obsolete Flyover decode")
        val layers = bodies.filter { R3dCodec.isR3d(it.second) }.sortedBy { it.first }
        if (layers.isEmpty()) return null
        val n = 1 shl z
        val clon = (x + 0.5) / n * 360.0 - 180.0
        val clat = Math.toDegrees(atan(sinh(Math.PI * (1 - 2 * (y + 0.5) / n))))
        val mLon = 111320.0 * cos(Math.toRadians(clat))
        val parts = ArrayList<Part>()
        val splatChunks = ArrayList<FloatArray>(); val splatColours = ArrayList<ByteArray>()
        val groups = ArrayList<FloatArray>()
        var ground = Double.NaN
        val decoded = layers.map { (_, raw) ->
            if (!wanted()) throw java.util.concurrent.CancellationException("Obsolete Flyover layer")
            val s = R3dCodec.dissect(raw)
            val heic = R3dCodec.findHeicPayloads(raw)
            Layer(R3dCodec.georeference(raw), R3dCodec.decodeMesh(raw, s, heic.firstOrNull()), heic,
                R3dCodec.decodeSoup(raw, s), R3dCodec.splatShading(raw))
        }
        fun enu(g: DoubleArray, p: FloatArray): DoubleArray {      // xyz local (count*3) -> east,north,h (count*3)
            val out = DoubleArray(p.size)
            for (i in 0 until p.size / 3) {
                val lx = p[3 * i].toDouble(); val ly = p[3 * i + 1].toDouble(); val lz = p[3 * i + 2].toDouble()
                val ex = g[9] + g[0] * lx + g[1] * ly + g[2] * lz
                val ey = g[10] + g[3] * lx + g[4] * ly + g[5] * lz
                val ez = g[11] + g[6] * lx + g[7] * ly + g[8] * lz
                val pp = Math.hypot(ex, ey); val th = Math.atan2(ez * A, pp * B)
                val lat = Math.atan2(ez + EP2 * B * Math.pow(Math.sin(th), 3.0), pp - E2 * A * Math.pow(Math.cos(th), 3.0))
                val lon = Math.atan2(ey, ex)
                val h = pp / Math.cos(lat) - A / sqrt(1 - E2 * Math.sin(lat) * Math.sin(lat))
                out[3 * i] = (Math.toDegrees(lon) - clon) * mLon
                out[3 * i + 1] = (Math.toDegrees(lat) - clat) * 111320.0
                out[3 * i + 2] = h
            }
            return out
        }
        for (layer in decoded) {
            if (!wanted()) throw java.util.concurrent.CancellationException("Obsolete Flyover geometry")
            val g = layer.geo; val mesh = layer.mesh; val heic = layer.heic; val soup = layer.soup
            var zMin = Double.POSITIVE_INFINITY; var zMax = Double.NEGATIVE_INFINITY
            if (mesh != null && heic.isNotEmpty()) {
                val e = enu(g, mesh.positions)
                if (ground.isNaN()) ground = percentile2(DoubleArray(e.size / 3) { e[3 * it + 2] })
                for (i in 0 until e.size / 3) { zMin = minOf(zMin, e[3 * i + 2]); zMax = maxOf(zMax, e[3 * i + 2]) }
                val v = FloatArray(mesh.faces.size * 5)
                for (c in mesh.faces.indices) {
                    val p = mesh.faces[c]; val t = mesh.uvIndices[c]
                    v[5 * c] = e[3 * p].toFloat(); v[5 * c + 1] = e[3 * p + 1].toFloat(); v[5 * c + 2] = (e[3 * p + 2] - ground).toFloat()
                    v[5 * c + 3] = frac(mesh.uv[2 * t]); v[5 * c + 4] = frac(mesh.uv[2 * t + 1])
                }
                parts.add(Part(v, mesh.faces.size, heic[0]))
            }
            if (soup.count > 0) {
                val e = enu(g, soup.xyz)
                val keep = ArrayList<Int>()
                val rgba = ByteArray(soup.count * 4)
                for (i in 0 until soup.count) {
                    for ((slot, ch) in intArrayOf(1, 2, 3, 0).withIndex()) {
                        val sc = soup.attrs[8 * i + ch] * 255f
                        rgba[4 * i + slot] = (if (sc.isFinite()) sc.toLong() and 255 else 0).toByte()
                    }
                    if (rgba[4 * i + 3] != 0.toByte()) keep.add(i)
                }
                val pos = FloatArray(keep.size * 9); val col = ByteArray(keep.size * 4)
                for ((k, i) in keep.withIndex()) {
                    for (j in 0 until 9) pos[9 * k + j] = e[9 * i + j].toFloat()
                    System.arraycopy(rgba, 4 * i, col, 4 * k, 4)
                }
                if (keep.isNotEmpty()) {
                    for (i in 0 until pos.size / 3) { zMin = minOf(zMin, pos[3 * i + 2].toDouble()); zMax = maxOf(zMax, pos[3 * i + 2].toDouble()) }
                    val sh = layer.shading?.takeIf { it[0].isFinite() && it[1].isFinite() && it[0] > 0f && it[0] <= 16f && it[1] > 0f }
                        ?: throw IOException("Missing splat shading constants in $z/$x/$y")
                    val first = splatChunks.sumOf { it.size / 3 }
                    groups.add(floatArrayOf(toHalf(sh[0]), toHalf(Math.pow(sh[1].toDouble(), sh[0].toDouble()).toFloat()),
                        first.toFloat(), (pos.size / 3).toFloat(), zMin.toFloat(), zMax.toFloat()))
                    splatChunks.add(pos); splatColours.add(col)
                }
            }
        }
        if (ground.isNaN()) {
            val hs2 = splatChunks.flatMap { c -> (0 until c.size / 3).map { c[3 * it + 2].toDouble() } }
            if (hs2.isEmpty()) return null
            ground = percentile2(hs2.toDoubleArray())
        }
        for (group in groups) { group[4] = (group[4] - ground).toFloat(); group[5] = (group[5] - ground).toFloat() }
        val verts = splatChunks.sumOf { it.size / 3 }
        val sb = java.nio.ByteBuffer.allocate(verts * 16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for ((pos, col) in splatChunks.zip(splatColours)) {
            for (v in 0 until pos.size / 3) {
                sb.putFloat(pos[3 * v]); sb.putFloat(pos[3 * v + 1]); sb.putFloat((pos[3 * v + 2] - ground).toFloat())
                val t = v / 3; sb.put(col, 4 * t, 4)
            }
        }
        if (parts.isEmpty() && verts == 0) return null
        return Tile(clat, clon, parts, sb.array(), verts,
            groups.fold(FloatArray(0)) { all, group -> all + group }, ground, hs, layers.map { it.first })
    }

    /** Purpose: match Metal half precision for the two splat alpha constants.
     * Invocation: loadTile records each layer's c and alphaPreFactor before WebGL upload.
     * Contract: ties round to even within the normal half range; values outside it stay unchanged.
     * Verification: source formula and existing Google Flyover oracle checks; WebView pixels remain unverified. */
    private fun toHalf(v: Float): Float {
        val bits = v.toRawBits(); val magnitude = bits and 0x7fffffff
        if (magnitude < 0x38800000 || magnitude > 0x477fefff) return v
        val rounded = magnitude + 0xfff + ((magnitude ushr 13) and 1)
        return Float.fromBits((bits and Int.MIN_VALUE) or (rounded and 0x7fffe000))
    }

    private fun frac(v: Float): Float { val f = v - Math.floor(v.toDouble()).toFloat(); return if (f >= 1f) 0f else f }
    private fun percentile2(a: DoubleArray): Double {
        a.sort(); val pos = 0.02 * (a.size - 1); val lo = pos.toInt(); val hi = minOf(lo + 1, a.size - 1)
        return a[lo] + (a[hi] - a[lo]) * (pos - lo)
    }

    companion object {
        const val MANIFEST_URL = "https://gspe35-ssl.ls.apple.com/geo_manifest/dynamic/config?application=geod&application_version=1&country_code=US&hardware=iPhone17,1&os=ios&os_build=24B156&os_version=27.2.1"
        const val SALT = "4cjLaD4jGRwlQ9U"
        private const val A = 6378137.0
        private const val F = 1 / 298.257223563
        private const val E2 = F * (2 - F)
        private const val B = A * (1 - F)
        private const val EP2 = (A * A - B * B) / (B * B)
    }
}
