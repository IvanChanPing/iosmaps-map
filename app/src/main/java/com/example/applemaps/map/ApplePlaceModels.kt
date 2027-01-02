package com.example.applemaps.map

import kotlin.math.abs

data class Review(
    val author: String,
    val text: String,
    val rating: Int? = null,
    val authorUri: String? = null,
    val relativePublishTime: String? = null,
    val avatarUrl: String? = null,
    val url: String? = null,         // vendor page of the review
)

data class PlaceAttribution(val text: String, val uri: String? = null)

data class PlacePhoto(
    val url: String,
    val caption: String? = null,
    val author: String? = null,
    val provider: String? = null,
    val actionUri: String? = null,
)

data class PlacePhotoAlbum(val title: String, val photos: List<PlacePhoto>)
data class PlaceAmenity(val name: String, val symbolName: String? = null)

/** One Apple rating (Overall, Customer Service, ...): [score] is 0..1, shown as a thumbs-up %. */
data class RatingCategory(val title: String, val score: Double, val count: Int? = null)

data class RestaurantMenuItem(
    val name: String,
    val description: String? = null,
    val price: String? = null,
    val imageUrl: String? = null,
    val sourceUrl: String? = null,
)

data class RestaurantMenuSection(val name: String, val items: List<RestaurantMenuItem>)

data class RestaurantMenu(
    val name: String? = null,
    val sourceUrl: String,
    val sourceName: String,
    val sections: List<RestaurantMenuSection>,
)

/**
 * A source-backed transaction offered by Apple for the selected place. [PlaceCardHeader] renders
 * these as Reserve, Tickets, Order, or Showtimes buttons; parser and live-place UI coverage is proven.
 */
enum class PlaceActionKind { RESERVE, TICKETS, ORDER, SHOWTIMES }

data class PlaceAction(val kind: PlaceActionKind, val url: String)

/** A guide the place is in (Apple PLACE_COLLECTION); [quote] = what the guide says about this place. */
data class PlaceGuide(
    val title: String,
    val publisher: String? = null,
    val photoUrl: String? = null,
    val url: String? = null,
    val placeCount: Int? = null,
    val quote: String? = null,
)

data class RelatedPlace(
    val id: String,
    val name: String,
    val rating: Double? = null,
    val ratingMaximum: Double? = null,
    val ratingCount: Int? = null,
    val ratingSource: String? = null,
    val poiType: Int? = null,   // Apple poiIcon attribute 6 = the map icon's number
)

data class PlaceBounds(
    val southLat: Double,
    val westLon: Double,
    val northLat: Double,
    val eastLon: Double,
)

data class VenueTerminal(val name: String, val levels: List<String>)
data class AirportBrowseCategory(val label: String, val query: String, val subcategories: List<String> = emptyList(),
    val subCategoryType: String? = null,   // BROWSE_SUBCATEGORY_TYPE_BUILDINGS = the list gets a terminal filter
    val metadata: String? = null)          // base64 suggestionEntryMetadata, names the category at any airport
data class PlaceAccessPoint(val lat: Double, val lon: Double, val walking: Boolean, val driving: Boolean)
data class AirportDetails(
    val code: String? = null,
    val terminals: List<VenueTerminal> = emptyList(),
    val airlines: List<String> = emptyList(),
    val browseCategories: List<AirportBrowseCategory> = emptyList(),
    val bounds: PlaceBounds? = null,
    val accessPoints: List<PlaceAccessPoint> = emptyList(),
    val elevationMeters: Double? = null,
    // VENUE_INFO ids (unsigned 64 bit, decimal): the airport, buildingId -> terminal name, levelId -> floor name, and the place
    // ids of the terminals themselves. Used by the airport category lists (AirportVenueSearch).
    val venueId: String? = null,
    val buildingNames: Map<String, String> = emptyMap(),
    val levelNames: Map<String, String> = emptyMap(),
    val buildingMuids: Set<String> = emptySet(),
    val terminalId: String? = null,   // buildingId when this is the card of one terminal: its lists hold only that terminal
) {
    /** "JFK", or "JFK Terminal 5" on a terminal's card. */
    val shortName: String? get() = listOfNotNull(code, terminalId?.let(buildingNames::get)).joinToString(" ").ifBlank { null }
}

/** A place shown in the sheet. Fields mirror the measured Apple card (title/category·locality/details). */
data class Place(
    val name: String,
    val category: String,     // "Train Station", "Restaurant", … (measured subtitle prefix)
    val locality: String,     // "Chelsea, Manhattan" (measured accent link)
    val address: String,
    val lat: Double,
    val lon: Double,
    // rich card fields — populated directly by the on-device Apple place client or configured Places SDK client
    val phone: String? = null,
    val website: String? = null,
    val hours: String? = null,
    val weeklyHours: List<String> = emptyList(),
    val open: Boolean? = null,
    val nextTransition: String? = null, // source-truth "Closes 7:00 PM" / "Opens tomorrow 9:00 AM"
    val rating: Double? = null,
    val ratingCount: Int? = null,
    val ratingCountFormatted: String? = null,
    val ratingSource: String? = null,
    val ratingSourceUrl: String? = null,
    val ratingLogoUrl: String? = null,
    val ratingCategories: List<RatingCategory> = emptyList(),
    val priceLevel: Int? = null,   // 1–4 → COST ribbon ($ .. $$$$); null = unknown (Google price_level 0 → null)
    val description: String? = null,
    val aboutAttribution: PlaceAttribution? = null,
    val amenities: List<String> = emptyList(),
    val amenityDetails: List<PlaceAmenity> = emptyList(),
    val photoLabels: List<String> = emptyList(),
    val photoUrls: List<String> = emptyList(),   // resolved provider image URIs shown by Coil
    val photoAttributionUrls: List<String?> = emptyList(),
    val photoAlbums: List<PlacePhotoAlbum> = emptyList(),
    val availablePhotoCount: Int? = null,
    val reviews: List<Review> = emptyList(),
    val alsoHere: List<String> = emptyList(),
    val relatedPlaces: List<RelatedPlace> = emptyList(),
    val airportDetails: AirportDetails? = null,
    val dataAttributions: List<PlaceAttribution> = emptyList(),
    val placeActions: List<PlaceAction> = emptyList(),
    val menuUrl: String? = null,
    val restaurantMenu: RestaurantMenu? = null,
    val addressLines: List<String> = emptyList(),   // as Apple splits them; [address] is the same on one line
    val amenityVisibleCount: Int? = null,           // rows Apple shows before MORE (expandThreshold)
    val acceptsApplePay: Boolean = false,
    val acceptsContactless: Boolean = false,
    val guides: List<PlaceGuide> = emptyList(),
) {
    val coords: String
        get() = "%.5f° %s, %.5f° %s".format(abs(lat), if (lat >= 0) "N" else "S", abs(lon), if (lon >= 0) "E" else "W")
}
