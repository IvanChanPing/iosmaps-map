package com.example.applemaps.map

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * Device-local translation of the former `appleplace.py` bridge. It performs the same Apple Maps Web
 * autocomplete request, opens the selected place page, and converts its server-rendered `shell-props`
 * place components into the app's existing [Place] model. No box endpoint or user-owned API key is used.
 */
internal object ApplePlaceClient {
    private const val USER_AGENT =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15"

    private val shellPropsPattern = Regex(
        """<script id="shell-props" type="application/json"[^>]*>(.*?)</script>""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )
    private val placeIdPattern = Regex(""""placeId"\s*:\s*"([^"]+)"""")

    private val amenityNames = mapOf(
        "ACCEPTS_APPLE_PAY" to "Apple Pay",
        "ACCEPTS_CREDIT_CARDS" to "Credit Cards",
        "HAS_FREE_WIFI" to "Free Wi-Fi",
        "WHEELCHAIR_ACCESSIBLE" to "Wheelchair Accessible",
        "HAS_DELIVERY" to "Delivery",
        "HAS_VEGETARIAN_OPTIONS" to "Vegetarian Options",
        "ACCEPTS_CONTACTLESS_PAYMENTS" to "Contactless Payments",
        "HAS_OUTDOOR_SEATING" to "Outdoor Seating",
        "GOOD_FOR_KIDS" to "Good for Kids",
        "HAS_STREET_PARKING" to "Street Parking",
        "GENDER_NEUTRAL_RESTROOM" to "Gender-Neutral Restrooms",
        "GOOD_FOR_GROUPS" to "Good for Groups",
        "TAKES_RESERVATIONS" to "Reservations",
    )

    /**
     * Resolves the selected consumer-map entity. A bridge-provided [selectedPlaceId] is authoritative:
     * autocomplete is only for searches that did not originate from Apple's selected annotation.
     */
    fun lookup(query: String, lat: Double, lon: Double, selectedPlaceId: String? = null): Place? {
        val placeId = selectedPlaceId?.takeIf { it.isNotBlank() && !it.startsWith("coordinate:") }
            ?: autocomplete(query, lat, lon) ?: return null
        val encodedId = URLEncoder.encode(placeId, Charsets.UTF_8.name())
        val html = get("https://maps.apple.com/place?place-id=$encodedId")
        return parsePlace(query, lat, lon, html)
    }

    /**
     * The address at a dropped pin, from the same request maps.apple.com sends after a long press (needs no bot-check cookie,
     * tested 2026-12-28). Name = "245 E 25th St", or the sea / park where there is no street. Null = Apple has nothing there.
     */
    fun addressAt(lat: Double, lon: Double): Place? {
        val body = JSONObject()
            .put("latlong", JSONObject().put("lat", lat).put("lng", lon))
            .put("analyticMetadata", analyticMetadata())
            .put("dcc", "US")
        val raw = JSONObject(post("https://maps.apple.com/data/rev-geo", body)).optJSONArray("mapsResult")
            ?.optJSONObject(0)?.optJSONObject("place") ?: return null
        val components = raw.optJSONArray("component")
        val street = (0 until (components?.length() ?: 0)).mapNotNull { components?.optJSONObject(it) }
            .firstOrNull { it.optString("type") == "COMPONENT_TYPE_ADDRESS_OBJECT" }?.optJSONArray("value")?.optJSONObject(0)
            ?.optJSONObject("addressObject")?.optJSONObject("address")?.optJSONObject("structuredAddress")
        // "Kips Bay, Manhattan", as on Apple's card
        val area = listOfNotNull(street?.optJSONArray("dependentLocality")?.optString(0), street?.optString("subLocality"))
            .filter { it.isNotBlank() }.distinct().joinToString(", ")
        val place = parseRawPlace("Marked Location", lat, lon, raw)
        // airportDetails: the road access points in this reply would show an "Airport Directory" on a plain street address
        return place.copy(category = "Marked Location", locality = area.ifBlank { place.locality }, lat = lat, lon = lon, airportDetails = null)
    }

    private fun analyticMetadata() = JSONObject()
        .put("appIdentifier", "com.apple.MapsWeb")
        .put("appMajorVersion", "1")
        .put("appMinorVersion", "1.7.372")
        .put("isInternalInstall", false)
        .put("isFromAPI", false)
        .put("serviceTag", JSONObject().put("tag", "00000000-0000-0000-0000-000000000000"))
        .put("sessionId", JSONObject().put("high", 1).put("low", 1))

    private fun autocomplete(query: String, lat: Double, lon: Double): String? {
        val body = JSONObject()
            .put("q", query)
            .put("latlong", JSONObject().put("lat", lat).put("lng", lon))
            .put("span", JSONObject().put("latitudeDelta", 0.05).put("longitudeDelta", 0.05))
            .put("analyticMetadata", analyticMetadata())
            .put("dcc", "US")
        val response = post("https://maps.apple.com/data/search-autocomplete", body)
        return placeIdPattern.find(response)?.groupValues?.get(1)
    }

    private fun connection(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        setRequestProperty("User-Agent", USER_AGENT)
        setRequestProperty("Origin", "https://maps.apple.com")
        setRequestProperty("Referer", "https://maps.apple.com/")
        connectTimeout = 15_000
        readTimeout = 15_000
        instanceFollowRedirects = true
    }

    private fun post(url: String, body: JSONObject): String {
        val conn = connection(url).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun get(url: String): String {
        val conn = connection(url).apply { setRequestProperty("Accept-Encoding", "gzip") }
        return try {
            val raw = conn.inputStream
            val stream = if (conn.contentEncoding.equals("gzip", ignoreCase = true)) GZIPInputStream(raw) else raw
            stream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    internal fun parsePlace(query: String, fallbackLat: Double, fallbackLon: Double, html: String): Place? {
        val encoded = shellPropsPattern.find(html)?.groupValues?.get(1) ?: return null
        val root = JSONObject(encoded)
        val cache = root.optJSONObject("initialState")?.optJSONObject("placeCache") ?: return null
        val cacheKey = cache.keys().asSequence().firstOrNull() ?: return null
        val rawPlace = cache.optJSONObject(cacheKey) ?: return null
        return parseRawPlace(query, fallbackLat, fallbackLon, rawPlace)
    }

    /** Purpose: share the same rich parser between live search objects and place-page objects.
     * Invocation: AppleBrowseClient and lookup. Contract: source components only, no invented details.
     * Verification: live Apple search/page contract; host parser test uses the retained real response. */
    internal fun parseRawPlace(query: String, fallbackLat: Double, fallbackLon: Double, rawPlace: JSONObject): Place {
        val components = linkedMapOf<String, JSONObject>()
        rawPlace.optJSONArray("component")?.let { array ->
            for (index in 0 until array.length()) {
                val component = array.optJSONObject(index) ?: continue
                component.optString("type").takeIf(String::isNotBlank)?.let { components.putIfAbsent(it, component) }
            }
        }

        fun componentValue(type: String): JSONObject? = components[type]
            ?.optJSONArray("value")?.optJSONObject(0)
        val entity = componentValue("COMPONENT_TYPE_ENTITY")?.optJSONObject("entity") ?: JSONObject()
        val categories = entity.optJSONArray("localizedCategory")
        var category: String? = null
        var broadCategory: String? = null
        if (categories != null) for (index in 0 until categories.length()) {
            val item = categories.optJSONObject(index) ?: continue
            val localized = firstString(item.opt("localizedName")) ?: continue
            if (broadCategory == null) broadCategory = localized
            if (item.optInt("level", 0) > 1 && category == null) category = localized
        }

        val containmentLine = componentValue("COMPONENT_TYPE_CONTAINMENT_PLACE")
            ?.optJSONObject("containmentPlace")?.optJSONObject("containmentLine")
            ?.optJSONArray("formatString")?.optString(0)
        val locality = containmentLine?.substringAfter("·", "")
            ?.replace(Regex("""\{/?s:s\}"""), "")?.trim()?.takeIf(String::isNotEmpty)

        val ratingComponent = components["COMPONENT_TYPE_RATING"]
        val rating = ratingComponent?.optJSONArray("value")?.optJSONObject(0)?.optJSONObject("rating")
        val ratingScore = rating?.optDouble("score", Double.NaN) ?: Double.NaN
        val ratingMaximum = rating?.optDouble("maxScore", Double.NaN) ?: Double.NaN

        // Live sample 2026-12-01: value[0] = overall, later values carry appleRatingCategory ("Customer Service", …);
        // only ratingType APPLE_RATING is a thumbs-up percentage (score/maxScore), other vendors are star scores.
        val ratingCategories = ratingComponent?.optJSONArray("value")?.let { values ->
            (0 until values.length()).mapNotNull { index ->
                val r = values.optJSONObject(index)?.optJSONObject("rating") ?: return@mapNotNull null
                if (r.optString("ratingType") != "APPLE_RATING") return@mapNotNull null
                val max = r.optDouble("maxScore", Double.NaN)
                val score = r.optDouble("score", Double.NaN)
                if (!max.isFinite() || max <= 0 || !score.isFinite()) return@mapNotNull null
                RatingCategory(firstString(r.opt("appleRatingCategory")) ?: "Overall", score / max,
                    r.optInt("numRatingsUsedForScore", 0).takeIf { it > 0 })
            }
        }.orEmpty()

        val placeInfo = componentValue("COMPONENT_TYPE_PLACE_INFO")?.optJSONObject("placeInfo")
        val center = placeInfo?.optJSONObject("center")
        val actualLat = center?.optDouble("lat", Double.NaN)?.takeIf(Double::isFinite) ?: fallbackLat
        val actualLon = center?.optDouble("lng", Double.NaN)?.takeIf(Double::isFinite) ?: fallbackLon
        val timezone = placeInfo?.optJSONObject("timezone")?.optString("identifier")
            ?.takeIf(String::isNotBlank) ?: "UTC"
        val hours = parseHours(components["COMPONENT_TYPE_BUSINESS_HOURS"], timezone)

        val amenityDetails = parseAmenities(components["COMPONENT_TYPE_AMENITIES"])
        val amenities = componentValue("COMPONENT_TYPE_AMENITIES")?.optJSONObject("amenities")
        val reviews = parseReviews(components["COMPONENT_TYPE_REVIEW"])
        val categorizedPhotos = parseCategorizedPhotos(components["COMPONENT_TYPE_CATEGORIZED_PHOTOS"])
        val photos = categorizedPhotos?.albums?.flatMap { it.photos }?.map { it.url }?.distinct()
            ?: parsePhotos(rawPlace.toString())
        val addressObject = componentValue("COMPONENT_TYPE_ADDRESS_OBJECT")?.optJSONObject("addressObject")
        val addressLines = addressObject?.optJSONArray("formattedAddressLines")
        val address = if (addressLines != null) (0 until addressLines.length())
            .mapNotNull { addressLines.optString(it).takeIf(String::isNotBlank) }.joinToString(", ")
        else ""
        val about = parseAbout(components, ::componentValue)
        val relatedPlaces = parseRelatedPlaces(components["COMPONENT_TYPE_TEMPLATE_PLACE"])
        val airportDetails = parseAirportDetails(components)
        val quickLinks = parseQuickLinks(components["COMPONENT_TYPE_QUICK_LINK"])
        val menuUrl = quickLinks.firstOrNull { it.title.equals("Menu", ignoreCase = true) }?.url
        val placeActions = parsePlaceActions(
            components["COMPONENT_TYPE_ACTION_DATA"],
            quickLinks,
            category ?: broadCategory,
        )

        return Place(
            name = firstString(entity.opt("name")) ?: query,
            category = category ?: broadCategory ?: "Place",
            locality = locality ?: addressObject?.optString("getDisplayLocality").orEmpty(),
            address = address.ifBlank { addressObject?.optString("shortAddress").orEmpty() },
            lat = actualLat,
            lon = actualLon,
            phone = entity.optString("phoneNumberFormatted").ifBlank {
                entity.optString("telephone").ifBlank { null }
            },
            website = entity.optString("url").ifBlank { null },
            hours = hours.today,
            weeklyHours = hours.week,
            open = hours.open,
            nextTransition = hours.nextTransition,
            rating = if (ratingScore.isFinite() && ratingMaximum > 0) ratingScore * 5.0 / ratingMaximum else null,
            ratingCount = rating?.optInt("numRatingsUsedForScore", 0)?.takeIf { it > 0 },
            ratingCountFormatted = rating?.optString("ratingsFormatted")?.ifBlank { null },
            ratingSource = ratingComponent?.optJSONObject("attribution")?.optString("displayName")?.ifBlank { null },
            // Live maps.apple.com place page 2026-12-04 (Townhouse Diner): attribution.attributionUrls = app schemes + "http://yelp.com/biz/<id>",
            // logoUrls = ".../button-yelp-logo-6.png", "...@2x.png".
            ratingSourceUrl = ratingComponent?.optJSONObject("attribution")?.optJSONArray("attributionUrls")?.let { a ->
                (0 until a.length()).map { a.optString(it) }.firstOrNull { it.startsWith("https://") || it.startsWith("http://") } },
            ratingLogoUrl = ratingComponent?.optJSONObject("attribution")?.optJSONArray("logoUrls")?.let { a ->
                val all = (0 until a.length()).map { a.optString(it) }.filter { it.startsWith("https://") }
                all.firstOrNull { "@2x" in it } ?: all.firstOrNull() },
            ratingCategories = ratingCategories,
            description = about.first,
            aboutAttribution = about.second,
            amenities = amenityDetails.map(PlaceAmenity::name),
            amenityDetails = amenityDetails,
            photoLabels = categorizedPhotos?.albums?.map(PlacePhotoAlbum::title).orEmpty(),
            photoUrls = photos,
            photoAttributionUrls = categorizedPhotos?.albums?.map { it.photos.firstOrNull()?.actionUri }.orEmpty(),
            photoAlbums = categorizedPhotos?.albums.orEmpty(),
            availablePhotoCount = categorizedPhotos?.available,
            reviews = reviews,
            alsoHere = relatedPlaces.map(RelatedPlace::name),
            relatedPlaces = relatedPlaces,
            addressLines = if (addressLines == null) emptyList() else (0 until addressLines.length()).mapNotNull { addressLines.optString(it).takeIf(String::isNotBlank) },
            amenityVisibleCount = amenities?.optInt("expandThreshold", 0)?.takeIf { it > 0 },
            acceptsApplePay = amenities?.optJSONArray("amenity")?.let { l -> (0 until l.length()).any { i ->
                l.optJSONObject(i)?.let { it.optBoolean("amenityPresent") && it.optString("amenityType") == "ACCEPTS_APPLE_PAY" } == true } } == true ||
                amenityDetails.any { it.symbolName == "applePay" },
            acceptsContactless = amenityDetails.any { it.symbolName == "nfcContactlessPayment" },
            guides = parseGuides(rawPlace),
            airportDetails = airportDetails,
            placeActions = placeActions,
            menuUrl = menuUrl,
        )
    }

    private data class QuickLink(val title: String, val url: String)

    /** Normalizes Apple's HTTPS quick links once for Menu and transactional-action resolution. */
    private fun parseQuickLinks(component: JSONObject?): List<QuickLink> {
        val values = component?.optJSONArray("value") ?: return emptyList()
        val result = mutableListOf<QuickLink>()
        for (valueIndex in 0 until values.length()) {
            val links = values.optJSONObject(valueIndex)?.optJSONObject("quickLink")
                ?.optJSONArray("quickLinkItem") ?: continue
            for (linkIndex in 0 until links.length()) {
                val link = links.optJSONObject(linkIndex) ?: continue
                val title = firstString(link.opt("title")) ?: link.optString("title")
                val url = link.optString("url").trim().takeIf { it.startsWith("https://") }
                if (title.isNotBlank() && url != null) result += QuickLink(title, url)
            }
        }
        return result
    }

    /**
     * Merges Apple's action-data providers with quick-link fallbacks. Only HTTPS-backed actions survive;
     * duplicate restaurant order/delivery/pickup variants collapse into one Order action. Covered by
     * exact-shape unit fixtures and exercised through live Reserve/Tickets/Order/Showtimes place cards.
     */
    private fun parsePlaceActions(
        component: JSONObject?,
        quickLinks: List<QuickLink>,
        placeCategory: String?,
    ): List<PlaceAction> {
        val movieTheater = placeCategory.equals("Movie Theater", ignoreCase = true)
        fun kindForCategory(category: String): PlaceActionKind? = when (category) {
            "quicklinks.restaurant_reservation" -> PlaceActionKind.RESERVE
            "quicklinks.buy_tickets" -> if (movieTheater) PlaceActionKind.SHOWTIMES else PlaceActionKind.TICKETS
            "quicklinks.restaurant_order_food",
            "quicklinks.restaurant_order_delivery",
            "quicklinks.restaurant_pickup" -> PlaceActionKind.ORDER
            else -> null
        }
        fun kindForTitle(title: String): PlaceActionKind? = when (title.trim().lowercase(Locale.US)) {
            "reserve", "reservation", "reservations" -> PlaceActionKind.RESERVE
            "tickets", "buy tickets" -> if (movieTheater) PlaceActionKind.SHOWTIMES else PlaceActionKind.TICKETS
            "order", "order online", "delivery", "pickup" -> PlaceActionKind.ORDER
            "showtimes" -> PlaceActionKind.SHOWTIMES
            else -> null
        }
        fun actionUrl(actionData: JSONObject): String? {
            val winningAdamId = actionData.opt("winningAdamId").takeUnless { it == null || it == JSONObject.NULL }
                ?.toString()?.takeIf(String::isNotBlank)
            val providers = actionData.optJSONArray("actionLink") ?: return null
            val ordered = (0 until providers.length()).mapNotNull(providers::optJSONObject)
                .sortedBy { provider ->
                    val adamId = provider.opt("appAdamId").takeUnless { it == null || it == JSONObject.NULL }?.toString()
                    if (winningAdamId != null && adamId == winningAdamId) 0 else 1
                }
            // Order links mostly come as App Clip links (appClipParams): DoorDash, Grubhub, Uber Eats, ... ordinary web addresses.
            // An "appclip." host only opens on an iPhone, so it is the last choice.
            val urls = listOf("quickLinkParams", "appClipParams").flatMap { kind -> ordered.flatMap { provider ->
                val links = provider.optJSONArray("link")
                (0 until (links?.length() ?: 0)).mapNotNull { links?.optJSONObject(it)?.optJSONObject(kind)?.optString("url")?.trim()?.takeIf { u -> u.startsWith("https://") } }
            } }
            return urls.firstOrNull { !it.startsWith("https://appclip.") } ?: urls.firstOrNull()
        }
        fun fallbackUrl(kind: PlaceActionKind): String? = quickLinks.firstOrNull {
            kindForTitle(it.title) == kind
        }?.url

        val resolved = linkedMapOf<PlaceActionKind, String>()
        component?.optJSONArray("value")?.let { values ->
            for (index in 0 until values.length()) {
                val actionData = values.optJSONObject(index)?.optJSONObject("actionData") ?: continue
                val kind = kindForCategory(actionData.optString("categoryId")) ?: continue
                val url = actionUrl(actionData) ?: fallbackUrl(kind) ?: continue
                resolved.putIfAbsent(kind, url)
            }
        }
        quickLinks.forEach { link ->
            kindForTitle(link.title)?.let { kind -> resolved.putIfAbsent(kind, link.url) }
        }
        return PlaceActionKind.entries.mapNotNull { kind -> resolved[kind]?.let { PlaceAction(kind, it) } }
    }

    private data class CategorizedPhotos(val albums: List<PlacePhotoAlbum>, val available: Int?)

    /** Maps Apple's airport/venue photo categories to the native tray's aligned cover-card model. */
    private fun parseCategorizedPhotos(component: JSONObject?): CategorizedPhotos? {
        val values = component?.optJSONArray("value") ?: return null
        val albums = mutableListOf<PlacePhotoAlbum>()
        var available: Int? = null
        for (valueIndex in 0 until values.length()) {
            val category = values.optJSONObject(valueIndex)?.optJSONObject("categorizedPhotos") ?: continue
            // The real general-photo group has no categoryName; missing label must not discard images.
            val label = firstString(category.opt("categoryName")) ?: "Photos"
            category.optInt("photosAvailable", 0).takeIf { it > 0 }?.let { available = (available ?: 0) + it }
            val photos = category.optJSONArray("photo") ?: continue
            val parsed = (0 until photos.length()).mapNotNull { index ->
                val raw = photos.optJSONObject(index) ?: return@mapNotNull null
                val url = photoUrl(raw) ?: return@mapNotNull null
                val attribution = raw.optJSONObject("attribution")
                PlacePhoto(
                    url = url,
                    caption = raw.optString("caption").ifBlank { null },
                    author = raw.optString("author").ifBlank { null },
                    provider = attribution?.optString("displayName")?.ifBlank { null },
                    actionUri = raw.optString("viewPhotoActionUrl").ifBlank {
                        attribution?.optString("baseActionUrl").orEmpty()
                    }.ifBlank { null },
                )
            }
            if (parsed.isNotEmpty()) albums += PlacePhotoAlbum(label, parsed)
        }
        return CategorizedPhotos(albums, available).takeIf { albums.isNotEmpty() }
    }

    private fun photoUrl(value: JSONObject?): String? {
        val photo = value?.optJSONObject("photo") ?: value ?: return null
        val versions = photo.optJSONArray("photoVersion") ?: photo.optJSONArray("photoVersions") ?: return null
        val candidates = (0 until versions.length()).mapNotNull { index ->
            val version = versions.optJSONObject(index) ?: return@mapNotNull null
            version.optString("url").takeIf(String::isNotBlank)?.let { version.optString("urlType") to it }
        }
        val selected = candidates.firstOrNull { (type, url) ->
            type == "URL_TYPE_AMP_TEMPLATE" || "{w}" in url || "{h}" in url
        }?.second ?: candidates.firstOrNull()?.second ?: return null
        return selected.replace("{w}", "1200").replace("{h}", "1200").replace("{c}", "bb").replace("{f}", "jpg")
    }

    private fun parseRelatedPlaces(component: JSONObject?): List<RelatedPlace> {
        val values = component?.optJSONArray("value") ?: return emptyList()
        val places = linkedMapOf<String, RelatedPlace>()
        for (valueIndex in 0 until values.length()) {
            val templates = values.optJSONObject(valueIndex)?.optJSONObject("templatePlace")
                ?.optJSONArray("templateData") ?: continue
            for (templateIndex in 0 until templates.length()) {
                val template = templates.optJSONObject(templateIndex) ?: continue
                val name = firstString(template.opt("title")) ?: continue
                val muid = template.optJSONObject("mapsId")?.optJSONObject("shardedId")
                    ?.optString("muid")?.takeIf { it.matches(Regex("[0-9]{1,20}")) } ?: continue
                val id = muid.toULongOrNull()?.toString(16)?.uppercase(Locale.US)?.let { "I$it" } ?: continue
                val ratingData = template.optJSONObject("footer")?.optJSONObject("ratingData")
                // Apple lists ratings per topic too (Atmosphere, Customer Service, ...); the tile shows the overall one, without a topic.
                val rating = ratingData?.optJSONArray("rating")?.let { l -> (0 until l.length()).mapNotNull(l::optJSONObject).let { all ->
                    all.firstOrNull { !it.has("appleRatingCategory") } ?: all.firstOrNull() } }
                places.putIfAbsent(
                    id,
                    RelatedPlace(
                        id = id,
                        name = name,
                        rating = rating?.optDouble("score", Double.NaN)?.takeIf(Double::isFinite),
                        ratingMaximum = rating?.optDouble("maxScore", Double.NaN)?.takeIf(Double::isFinite),
                        ratingCount = rating?.optInt("numRatingsUsedForScore", 0)?.takeIf { it > 0 },
                        ratingSource = ratingData?.optString("vendorName")?.ifBlank { null },
                        poiType = template.optJSONObject("poiIcon")?.optJSONArray("attribute")?.let { l -> (0 until l.length()).mapNotNull(l::optJSONObject)
                            .firstOrNull { it.optInt("key") == 6 }?.optInt("value") },
                    ),
                )
            }
        }
        return places.values.toList()
    }

    private fun parseAbout(
        components: Map<String, JSONObject>,
        componentValue: (String) -> JSONObject?,
    ): Pair<String?, PlaceAttribution?> {
        val block = componentValue("COMPONENT_TYPE_TEXT_BLOCK")?.optJSONObject("textBlock")
        val text = firstString(components["COMPONENT_TYPE_ABOUT"]?.opt("value"))
            ?: block?.let { firstString(it.opt("text")) }
            ?: firstString(components["COMPONENT_TYPE_RESULT_SNIPPET"]?.opt("value"))
        val title = block?.let { firstString(it.opt("title")) }
        val uri = block?.optString("attributionUrl")?.ifBlank { null }
        return text to title?.let { PlaceAttribution(it, uri) }
    }

    private fun parseAirportDetails(components: Map<String, JSONObject>): AirportDetails? {
        fun first(type: String, key: String): JSONObject? = components[type]
            ?.optJSONArray("value")?.optJSONObject(0)?.optJSONObject(key)

        val boundsJson = first("COMPONENT_TYPE_BOUNDS", "bounds")?.optJSONObject("mapRegion")
        val bounds = boundsJson?.let {
            PlaceBounds(
                it.optDouble("southLat"), it.optDouble("westLng"),
                it.optDouble("northLat"), it.optDouble("eastLng"),
            ).takeIf { b -> listOf(b.southLat, b.westLon, b.northLat, b.eastLon).all(Double::isFinite) }
        }

        val venue = first("COMPONENT_TYPE_VENUE_INFO", "venueInfo")
        val featureVenue = venue?.optJSONObject("featureValue")?.optJSONObject("featureVenue")
        // A terminal's own card: its airport, its one building and that building's floors
        val featureBuilding = venue?.optJSONObject("featureValue")?.optJSONObject("featureBuilding")
        val terminal = featureBuilding?.optJSONObject("building")
        val container = (featureVenue ?: featureBuilding)?.optJSONObject("venueContainer")
        val levelNames = linkedMapOf<String, String>()
        (featureVenue ?: featureBuilding)?.optJSONArray("level")?.let { levels ->
            for (index in 0 until levels.length()) {
                val level = levels.optJSONObject(index) ?: continue
                val id = level.optString("levelId")
                if (id.isBlank()) continue
                firstString(level.optJSONObject("label")?.opt("name"))?.let { levelNames[id] = it }
            }
        }
        val terminals = mutableListOf<VenueTerminal>()
        val buildingNames = linkedMapOf<String, String>()
        val buildingMuids = linkedSetOf<String>()
        featureVenue?.optJSONArray("building")?.let { buildings ->
            for (index in 0 until buildings.length()) {
                val building = buildings.optJSONObject(index) ?: continue
                val name = firstString(building.optJSONObject("label")?.opt("name")) ?: continue
                val ids = building.optJSONArray("levelId")
                val levels = if (ids == null) emptyList() else (0 until ids.length())
                    .mapNotNull { levelNames[ids.optString(it)] }.distinct()
                terminals += VenueTerminal(name, levels)
                building.optString("buildingId").takeIf(String::isNotBlank)?.let { buildingNames[it] = name }
                building.optString("muid").takeIf(String::isNotBlank)?.let { buildingMuids += it }
            }
        }
        val airlines = venue?.optJSONObject("itemList")?.optJSONArray("item")?.let { items ->
            (0 until items.length()).mapNotNull { items.optString(it).takeIf(String::isNotBlank) }
        }.orEmpty()
        val terminalId = terminal?.optString("buildingId")?.ifBlank { null }
        val terminalName = firstString(terminal?.optJSONObject("label")?.opt("name"))
        if (terminalId != null && terminalName != null) buildingNames[terminalId] = terminalName
        // Apple sends no bounds for some terminals: about 1 km around it is enough, its places are picked by terminalId
        val middle = first("COMPONENT_TYPE_PLACE_INFO", "placeInfo")?.optJSONObject("center")
        val searchBounds = bounds ?: middle?.takeIf { terminalId != null }?.let {
            PlaceBounds(it.optDouble("lat") - 0.01, it.optDouble("lng") - 0.015, it.optDouble("lat") + 0.01, it.optDouble("lng") + 0.015)
        }?.takeIf { b -> b.southLat.isFinite() && b.westLon.isFinite() }
        val code = container?.optJSONObject("label")
            ?.optString("nameShort")?.ifBlank { null }

        val browse = first("COMPONENT_TYPE_BROWSE_CATEGORIES", "browseCategories")
            ?.optJSONArray("browseCategory")
        val categories = if (browse == null) emptyList() else (0 until browse.length()).mapNotNull { index ->
            val item = browse.optJSONObject(index) ?: return@mapNotNull null
            val label = item.optString("displayString").ifBlank { return@mapNotNull null }
            val query = item.optString("popularDisplayToken").ifBlank { label }
            val sub = item.optJSONArray("subCategory")?.let { array ->
                (0 until array.length()).mapNotNull { array.optJSONObject(it)?.optString("displayString")?.takeIf(String::isNotBlank) }
            }.orEmpty()
            AirportBrowseCategory(label, query, sub,
                subCategoryType = item.optString("subCategoryType").ifBlank { null },
                metadata = item.optString("suggestionEntryMetadata").ifBlank { null })
        }

        val access = first("COMPONENT_TYPE_ROAD_ACCESS_INFO", "accessInfo")
            ?.optJSONArray("roadAccessPoint")
        val accessPoints = if (access == null) emptyList() else (0 until access.length()).mapNotNull { index ->
            val point = access.optJSONObject(index) ?: return@mapNotNull null
            val location = point.optJSONObject("location") ?: return@mapNotNull null
            val lat = location.optDouble("lat", Double.NaN)
            val lon = location.optDouble("lng", Double.NaN)
            if (!lat.isFinite() || !lon.isFinite()) return@mapNotNull null
            PlaceAccessPoint(
                lat = lat,
                lon = lon,
                walking = point.optString("walkingDirection").isNotBlank(),
                driving = point.optString("drivingDirection").isNotBlank(),
            )
        }
        val elevation = first("COMPONENT_TYPE_FACTOID", "factoid")
            ?.takeIf { it.optString("entryType") == "ELEVATION" }
            ?.optDouble("number", Double.NaN)?.takeIf(Double::isFinite)

        val venueId = container?.optString("venueId")?.ifBlank { null }
            ?: venue?.optJSONArray("venueFeatureId")?.optJSONObject(0)?.optString("venueId")?.ifBlank { null }
        return AirportDetails(code, terminals, airlines, categories, searchBounds, accessPoints, elevation,
            venueId = venueId, buildingNames = buildingNames, levelNames = levelNames, buildingMuids = buildingMuids,
            terminalId = terminalId)
            .takeIf { code != null || terminals.isNotEmpty() || categories.isNotEmpty() || accessPoints.isNotEmpty() }
    }

    private data class ParsedHours(val today: String?, val open: Boolean?, val nextTransition: String?, val week: List<String> = emptyList())

    private val EVERY_DAY = listOf("MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY", "SATURDAY", "SUNDAY")
    private fun timeRange(from: Int, to: Int) = if (from == 0 && to == 86_400) "Open 24 hours" else "${formatTime(from)} – ${formatTime(to)}"

    /** Guide publishers by vendor id or, when Apple leaves that out, by publisher number. Unknown ones are shown without a name. */
    private val GUIDE_PUBLISHERS = mapOf("com.infatuation" to "The Infatuation", "com.timeout" to "Time Out", "com.lonelyplanet" to "Lonely Planet",
        "com.alltrails" to "AllTrails", "com.louisvuitton" to "Louis Vuitton", "com.apple.podcasts" to "Apple Podcasts", "com.viator" to "Viator", "13555729779554363226" to "Viator")

    /** Every guide is its own PLACE_COLLECTION component, so this reads the whole list and not the first of a type. */
    private fun parseGuides(rawPlace: JSONObject): List<PlaceGuide> {
        val list = rawPlace.optJSONArray("component") ?: return emptyList()
        return (0 until list.length()).mapNotNull(list::optJSONObject).filter { it.optString("type") == "COMPONENT_TYPE_PLACE_COLLECTION" }.mapNotNull { c ->
            val g = c.optJSONArray("value")?.optJSONObject(0)?.optJSONObject("placeCollection") ?: return@mapNotNull null
            val title = firstString(g.opt("displayTitle")) ?: return@mapNotNull null
            val ids = listOf(c.optJSONObject("attribution")?.optString("vendorId"),
                g.optJSONObject("publisher")?.optJSONObject("publisherId")?.optJSONObject("shardedId")?.optString("muid"))
            PlaceGuide(title, ids.firstNotNullOfOrNull { GUIDE_PUBLISHERS[it] }, photoUrl(g.optJSONArray("photo")?.optJSONObject(0))?.replace("/1200x1200", "/640x640"),
                g.optString("url").takeIf { it.startsWith("https://") }, g.optInt("numItems", 0).takeIf { it > 0 }, firstString(g.opt("collectionItemDescription"))?.trim())
        }
    }

    private fun parseHours(component: JSONObject?, timezone: String): ParsedHours {
        val weekly = component?.optJSONArray("value")?.optJSONObject(0)
            ?.optJSONObject("businessHours")?.optJSONArray("weeklyHours")
            ?: return ParsedHours(null, null, null)
        val byDay = linkedMapOf<String, MutableList<Pair<Int, Int>>>()
        for (index in 0 until weekly.length()) {
            val entry = weekly.optJSONObject(index) ?: continue
            val ranges = mutableListOf<Pair<Int, Int>>()
            entry.optJSONArray("timeRange")?.let { array ->
                for (rangeIndex in 0 until array.length()) {
                    val range = array.optJSONObject(rangeIndex) ?: continue
                    if (range.has("from") && range.has("to")) ranges += range.optInt("from") to range.optInt("to")
                }
            }
            entry.optJSONArray("day")?.let { days ->
                for (dayIndex in 0 until days.length()) (if (days.optString(dayIndex) == "EVERYDAY") EVERY_DAY else listOf(days.optString(dayIndex)))
                    .forEach { byDay.getOrPut(it) { mutableListOf() }.addAll(ranges) }
            }
        }
        val now = runCatching { ZonedDateTime.now(ZoneId.of(timezone)) }.getOrElse { ZonedDateTime.now(ZoneId.of("UTC")) }
        val dayNames = EVERY_DAY
        val week = dayNames.mapNotNull { day -> byDay[day]?.let { ranges ->
            day.lowercase().replaceFirstChar(Char::uppercase) + ": " +
                ranges.joinToString(", ") { (from, to) -> timeRange(from, to) }
        } }
        val todayRanges = byDay[dayNames[now.dayOfWeek.value - 1]].orEmpty().sortedBy(Pair<Int, Int>::first)
        val todayText = todayRanges.takeIf(List<Pair<Int, Int>>::isNotEmpty)
            ?.joinToString(", ") { (from, to) -> timeRange(from, to) }
        val nowSeconds = now.hour * 3600 + now.minute * 60 + now.second
        val active = todayRanges.firstOrNull { (from, to) -> nowSeconds in from until to }
        if (active != null) return ParsedHours(todayText, true, "Closes ${formatTime(active.second)}", week)
        val laterToday = todayRanges.firstOrNull { it.first > nowSeconds }
        if (laterToday != null) return ParsedHours(todayText, false, "Opens ${formatTime(laterToday.first)}", week)
        for (delta in 1..7) {
            val nextDay = dayNames[(now.dayOfWeek.value - 1 + delta) % 7]
            val nextRange = byDay[nextDay].orEmpty().minByOrNull(Pair<Int, Int>::first) ?: continue
            val prefix = if (delta == 1) "tomorrow " else "${nextDay.lowercase().replaceFirstChar(Char::uppercase)} "
            return ParsedHours(todayText, false, "Opens $prefix${formatTime(nextRange.first)}", week)
        }
        return ParsedHours(todayText, false, null, week)
    }

    private fun formatTime(seconds: Int): String {
        val normalized = Math.floorMod(seconds, 86_400)
        val hour = normalized / 3600
        val minute = normalized % 3600 / 60
        val suffix = if (hour < 12) "AM" else "PM"
        val hour12 = (hour % 12).takeIf { it != 0 } ?: 12
        return String.format(Locale.US, "%d:%02d %s", hour12, minute, suffix)
    }

    private fun parseAmenities(component: JSONObject?): List<PlaceAmenity> {
        val container = component?.optJSONArray("value")?.optJSONObject(0)
            ?.optJSONObject("amenities") ?: return emptyList()
        val result = linkedMapOf<String, PlaceAmenity>()
        container.optJSONArray("amenityV2")?.let { amenities ->
            for (index in 0 until amenities.length()) {
                val amenity = amenities.optJSONObject(index) ?: continue
                if (!amenity.optBoolean("amenityPresent")) continue
                val name = firstString(amenity.opt("name")) ?: continue
                result[name] = PlaceAmenity(name, amenity.optString("symbolImageName").ifBlank { null })
            }
        }
        if (result.isEmpty()) container.optJSONArray("amenity")?.let { amenities ->
            for (index in 0 until amenities.length()) {
                val amenity = amenities.optJSONObject(index) ?: continue
                if (!amenity.optBoolean("amenityPresent")) continue
                val type = amenity.optString("amenityType").takeIf(String::isNotBlank) ?: continue
                val name = amenityNames[type] ?: type.lowercase().split('_')
                    .joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
                result.putIfAbsent(name, PlaceAmenity(name))
            }
        }
        return result.values.toList()
    }

    /** reviewTime is seconds since 2001-01-01 UTC (Apple reference date; sample 805300334 -> 2026-07). Our own wording. */
    private fun relativeReviewTime(sinceRef: Long): String {
        val days = (System.currentTimeMillis() / 1000 - (978_307_200L + sinceRef)) / 86_400
        return when {
            days < 1 -> "Today"
            days < 2 -> "Yesterday"
            days < 7 -> "$days days ago"
            days < 14 -> "Last week"
            days < 30 -> "${days / 7} weeks ago"
            days < 60 -> "Last month"
            days < 365 -> "${days / 30} months ago"
            days < 730 -> "Last year"
            else -> "${days / 365} years ago"
        }
    }

    private fun parseReviews(component: JSONObject?): List<Review> {
        val values = component?.optJSONArray("value") ?: return emptyList()
        val result = mutableListOf<Review>()
        for (index in 0 until values.length()) {
            val review = values.optJSONObject(index)?.optJSONObject("review") ?: continue
            val text = firstString(review.opt("snippet"))?.trim().orEmpty()
            if (text.isEmpty()) continue
            // Live sample 2026-12-04: review = {snippet, reviewTime (s since 2001-01-01), reviewer{name, image{photoVersion[{width,url}]}},
            // reviewId, rating{score,maxScore}, viewReviewActionUrl}. Any field may be absent.
            val reviewer = review.optJSONObject("reviewer")
            val versions = reviewer?.optJSONObject("image")?.optJSONArray("photoVersion")
            val avatar = versions?.let { v -> (0 until v.length()).mapNotNull { v.optJSONObject(it) }
                .maxByOrNull { it.optInt("width") }?.optString("url")?.takeIf { it.startsWith("https://") } }
            val score = review.optJSONObject("rating")?.let { r ->
                val s = r.optDouble("score", Double.NaN); val m = r.optDouble("maxScore", 5.0)
                if (s.isFinite() && m > 0) Math.round(s * 5.0 / m).toInt() else null }
            val time = review.optLong("reviewTime", 0L).takeIf { it > 0 }?.let { relativeReviewTime(it) }
            result += Review(
                author = reviewer?.optString("name").orEmpty(),
                text = text,
                rating = score,
                relativePublishTime = time,
                avatarUrl = avatar,
                url = review.optString("viewReviewActionUrl").takeIf { it.startsWith("https://") || it.startsWith("http://") },
            )
        }
        return result
    }

    internal fun parsePhotos(blob: String): List<String> {
        val normalizedBlob = blob
            .replace(Regex("""\\+/"""), "/")
            .replace(Regex("""\\+u0026""", RegexOption.IGNORE_CASE), "&")
        val photoPattern = Regex(
            """https://[^"\\ ]*(?:mzstatic\.com|otstatic\.com)[^"\\ ]*?\.(?:jpg|jpeg|png|webp)[^"\\ ]*""",
            RegexOption.IGNORE_CASE,
        )
        val sizePattern = Regex("""/\d+x\d+([a-z]{0,2})\.(jpg|jpeg|png|webp)""", RegexOption.IGNORE_CASE)
        return photoPattern.findAll(normalizedBlob).map { match ->
            sizePattern.replace(match.value) { size -> "/1200x1200${size.groupValues[1]}.${size.groupValues[2]}" }
        }.distinct().toList()
    }

    private fun firstString(value: Any?): String? = when (value) {
        is String -> value.takeIf(String::isNotBlank)
        is JSONArray -> (0 until value.length()).asSequence().mapNotNull { firstString(value.opt(it)) }.firstOrNull()
        is JSONObject -> value.optString("stringValue").takeIf(String::isNotBlank)
            ?: listOf("localizedName", "name", "displayName", "text", "title").asSequence()
                .mapNotNull { key -> firstString(value.opt(key)) }.firstOrNull()
        else -> null
    }
}
