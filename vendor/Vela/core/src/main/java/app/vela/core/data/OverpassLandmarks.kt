package app.vela.core.data

import app.vela.core.model.Landmark
import app.vela.core.model.LandmarkKind
import app.vela.core.model.LatLng
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import okhttp3.OkHttpClient

/**
 * Fetches NAMED, drive-visible landmark POIs (fuel / fast food / pharmacy / bank / cafe / supermarket) near a
 * route from **Overpass** (OpenStreetMap's keyless query API), for Google-style spoken turn cues
 * ("turn right at the Shell"). NAMED-only, so a cue is always a specific, unambiguous business rather than a
 * vague "the cafe". Sibling of [OverpassTrafficSignals] / [OverpassPois]: same keyless Overpass + mirror
 * failover ([OverpassEndpoints]) + best-effort contract (any failure → empty list, guidance simply omits the
 * clause), queried ONCE per driven route (not per fix).
 *
 * Coverage is OSM's — dense in US/EU urban+suburban areas, thin in rural/developing regions; where a business
 * isn't mapped, no cue is added (never wrong, just absent — same tradeoff as the traffic-signal fetch).
 */
object OverpassLandmarks {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Resp(val elements: List<El> = emptyList())

    @Serializable
    private data class El(val lat: Double? = null, val lon: Double? = null, val tags: Map<String, String>? = null)

    /** Named landmark POIs within the route's bounding box (padded a little). Best-effort: failure → empty. */
    @OptIn(ExperimentalSerializationApi::class)
    fun fetchAlong(http: OkHttpClient, polyline: List<LatLng>, limit: Int = 2000): List<Landmark> {
        if (polyline.size < 2) return emptyList()
        val pad = 0.003 // ~300 m, matching OverpassTrafficSignals.fetchAlong
        val s = polyline.minOf { it.lat } - pad
        val n = polyline.maxOf { it.lat } + pad
        val w = polyline.minOf { it.lng } - pad
        val e = polyline.maxOf { it.lng } + pad
        val box = "($s,$w,$n,$e)"
        // Only categories a driver actually spots from the road, and only NAMED ones. One node-selector per
        // category so kindOf can read the tag back off the response.
        val query = "[out:json][timeout:25];(" +
            "node[\"amenity\"=\"fuel\"][\"name\"]$box;" +
            "node[\"amenity\"=\"fast_food\"][\"name\"]$box;" +
            "node[\"amenity\"=\"pharmacy\"][\"name\"]$box;" +
            "node[\"amenity\"=\"bank\"][\"name\"]$box;" +
            "node[\"amenity\"=\"cafe\"][\"name\"]$box;" +
            "node[\"shop\"=\"supermarket\"][\"name\"]$box;" +
            ");out $limit;"
        return OverpassEndpoints.run(http, query) { body ->
            json.decodeFromStream<Resp>(body.byteStream()).elements.mapNotNull { el ->
                val lat = el.lat ?: return@mapNotNull null
                val lng = el.lon ?: return@mapNotNull null
                val kind = kindOf(el.tags) ?: return@mapNotNull null
                Landmark(LatLng(lat, lng), el.tags?.get("name"), kind)
            }
        } ?: emptyList()
    }

    private fun kindOf(tags: Map<String, String>?): LandmarkKind? = when {
        tags == null -> null
        tags["amenity"] == "fuel" -> LandmarkKind.FUEL
        tags["amenity"] == "fast_food" -> LandmarkKind.FAST_FOOD
        tags["amenity"] == "pharmacy" -> LandmarkKind.PHARMACY
        tags["amenity"] == "bank" -> LandmarkKind.BANK
        tags["amenity"] == "cafe" -> LandmarkKind.CAFE
        tags["shop"] == "supermarket" -> LandmarkKind.SUPERMARKET
        else -> null
    }
}
