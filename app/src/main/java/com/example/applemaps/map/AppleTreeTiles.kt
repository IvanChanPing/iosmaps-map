package com.example.applemaps.map

import com.google.protobuf.CodedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AppleTreeTiles — Apple's 3D street trees for the web map's 3D mode (2026-12-28), port of iosmaps-core fb76e13.
 * places(): the tree places of one street-detail tile (style 58, zoom 15 or 16). The page asks for at most 9 of them, only
 * in 3D; the streets in the tile are dropped here and never reach the page.
 * model(): one tree model (style 59 DVas) with its materials (style 60 DvMt) as one mesh. There are about ten in all.
 * Requests: tiles like AppleBuildingTiles (Maps-Tile-* headers, HMAC token); models and materials with a signed address
 * (accessKey = expiry_nonce_base64(AES-256-CBC(SHA-256(salt + token + nonce), iv 0, path?query + expiry + nonce))).
 * Called on WebView network threads (ConsumerMapController, /__iosmaps/trees/ and /__iosmaps/treemodel/).
 * Memory only: places at most 4 MB, models for the life of the app. Formats: street_trees.cpp.
 */
internal object AppleTreeTiles {
    private const val SALT = "4cjLaD4jGRwlQ9U"
    private const val MAX_RESPONSE = 16 * 1024 * 1024
    private const val PLACES_BYTES = 4_000_000
    private const val LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private const val DIGITS = "0123456789"

    private external fun decodePlaces(tile: ByteArray): ByteArray
    private external fun materials(model: ByteArray, map: Long): LongArray
    private external fun buildModel(model: ByteArray, map: Long, materials: Array<ByteArray>): ByteArray

    private class Tileset(val address: String, val version: String)
    private class Service(val token: String, val sets: Map<Int, Tileset>) {
        fun set(style: Int) = sets[style] ?: throw IOException("manifest has no style $style")
    }
    private class Refused(message: String) : IOException(message)

    private val random = SecureRandom()
    private var service: Service? = null
    private var placesBytes = 0
    private val placesCache = LinkedHashMap<String, ByteArray>(32, 0.75f, true)
    private val models = HashMap<String, ByteArray>()

    fun places(z: Int, x: Int, y: Int): ByteArray {
        if (!AppleBuildingTiles.nativeAvailable()) throw IOException("native decoder missing")
        if (z !in 15..16 || x !in 0 until (1 shl z) || y !in 0 until (1 shl z)) throw IOException("bad tile $z/$x/$y")
        val key = "$z/$x/$y"
        synchronized(placesCache) { placesCache[key] }?.let { return it }
        val places = decodePlaces(withService { tile(it, z, x, y) })
        synchronized(placesCache) {
            placesBytes += places.size - (placesCache.put(key, places)?.size ?: 0)
            val entries = placesCache.entries.iterator()
            while (placesBytes > PLACES_BYTES && entries.hasNext()) { placesBytes -= entries.next().value.size; entries.remove() }
        }
        return places
    }

    fun model(asset: Long, map: Long): ByteArray {
        if (!AppleBuildingTiles.nativeAvailable()) throw IOException("native decoder missing")
        if (asset ushr 32 != 0x11080000L) throw IOException("not a tree model")
        val key = "$asset/$map"
        synchronized(models) { models[key] }?.let { return it }
        val model = withService { asset(it, 59, asset, "DVas") }
        val sheets = materials(model, map).map { id -> withService { asset(it, 60, id, "DvMt") } }.toTypedArray()
        return buildModel(model, map, sheets).also { synchronized(models) { models[key] = it } }
    }

    /** Runs a request; Apple refusing it (401 / 403) means an old token: read the manifest again once. */
    private fun <T> withService(request: (Service) -> T): T {
        val used = service(null)
        return try { request(used) } catch (_: Refused) { request(service(used)) }
    }

    @Synchronized private fun service(refused: Service?): Service {
        val now = service
        return if (now != null && now !== refused) now else readManifest().also { service = it }
    }

    private fun tile(s: Service, z: Int, x: Int, y: Int): ByteArray {
        val set = s.set(58)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(MessageDigest.getInstance("SHA-512").digest((SALT + s.token).toByteArray()), "HmacSHA256"))
        val query = URL(set.address).query?.let { "$it&" }.orEmpty()
        return get(set.address, mapOf(
            "Maps-Tile-X" to "$x", "Maps-Tile-Y" to "$y", "Maps-Tile-Z" to "$z",
            "Maps-Tile-Style" to "${query}style=58&size=2&scale=0&v=${set.version}",
            "Maps-Auth-Token" to Base64.getEncoder().encodeToString(mac.doFinal(set.version.toByteArray())),
        ), "s58 $z/$x/$y", missingIsEmpty = true)
    }

    private fun asset(s: Service, style: Int, id: Long, magic: String): ByteArray {
        val set = s.set(style)
        val base = URL(set.address)
        val path = "${base.path}/${id.toULong()}/${set.version}"
        val query = "style=$style&preflight=2&sid=${pick(DIGITS, 40)}"
        val nonce = pick(LETTERS, 16)
        val expiry = "${System.currentTimeMillis() / 1000 + 4200}"
        val key = MessageDigest.getInstance("SHA-256").digest((SALT + s.token + nonce).toByteArray())
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
        val access = "${expiry}_${nonce}_" + Base64.getEncoder().encodeToString(cipher.doFinal("$path?$query$expiry$nonce".toByteArray()))
        var body = get("https://${base.host}$path?$query&accessKey=${URLEncoder.encode(access, "UTF-8")}", emptyMap(), "$magic ${id.toULong()}")
        if (body.size > 2 && body[0] == 0x1f.toByte() && body[1] == 0x8b.toByte())
            body = GZIPInputStream(body.inputStream()).use { readAll(it, magic) }
        if (body.size < 4 || String(body, 0, 4, Charsets.ISO_8859_1) != magic) throw IOException("bad $magic body")
        return body
    }

    private fun pick(letters: String, count: Int) = String(CharArray(count) { letters[random.nextInt(letters.length)] })

    /** [missingIsEmpty]: an area without street detail may answer 404 / 204; that means no trees, not a failure. */
    private fun get(address: String, headers: Map<String, String>, what: String, missingIsEmpty: Boolean = false): ByteArray {
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 20_000
            connection.readTimeout = 20_000
            for ((name, value) in headers) connection.setRequestProperty(name, value)
            val status = connection.responseCode
            if (status == 401 || status == 403) throw Refused("HTTP $status $what")
            if (missingIsEmpty && (status == 404 || status == 204)) return ByteArray(0)
            if (status != 200) throw IOException("HTTP $status $what")
            return connection.inputStream.use { readAll(it, what) }
        } finally { connection.disconnect() }
    }

    private fun readAll(input: InputStream, what: String): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            if (count > MAX_RESPONSE - output.size()) throw IOException("response too large $what")
            output.write(buffer, 0, count)
        }
    }

    /** Geo manifest -> token and the first style 58 / 59 / 60 tileset of scale 0, size 2 (core apple_tiles.cpp readManifest). */
    private fun readManifest(): Service {
        val input = CodedInputStream.newInstance(get(AppleBuildingTiles.MANIFEST, emptyMap(), "manifest"))
        var token: String? = null
        val records = ArrayList<ByteArray>()
        while (true) when (val tag = input.readTag()) {
            0 -> break
            18 -> records += input.readByteArray()
            242 -> token = input.readStringRequireUtf8()
            else -> if (!input.skipField(tag)) throw IOException("Invalid manifest field")
        }
        val sets = HashMap<Int, Tileset>()
        for (record in records) {
            val fields = CodedInputStream.newInstance(record)
            var address: String? = null
            var first: ByteArray? = null
            var style = -1; var scale = -1; var size = -1
            while (true) when (val tag = fields.readTag()) {
                0 -> break
                10 -> address = fields.readStringRequireUtf8()
                24 -> style = fields.readUInt32()
                42 -> fields.readByteArray().let { if (first == null) first = it }
                48 -> scale = fields.readUInt32()
                56 -> size = fields.readUInt32()
                else -> if (!fields.skipField(tag)) throw IOException("Invalid tileset field")
            }
            val url = address ?: continue
            val version = CodedInputStream.newInstance(first ?: continue)
            if (style !in 58..60 || scale != 0 || size != 2 || style in sets) continue
            if (URL(url).run { protocol != "https" || !host.endsWith(".ls.apple.com") }) throw IOException("unsupported tileset host")
            while (true) when (val tag = version.readTag()) {
                0 -> break
                8 -> sets[style] = Tileset(url, "${version.readUInt32().toUInt()}")
                else -> if (!version.skipField(tag)) throw IOException("Invalid version field")
            }
        }
        return Service(token ?: throw IOException("manifest lacks authorization"), sets)
    }
}
