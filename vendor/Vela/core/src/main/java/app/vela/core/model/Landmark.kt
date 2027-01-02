package app.vela.core.model

/**
 * A named, drive-visible POI used as a spoken turn landmark — Google-style "turn right at the Shell".
 *
 * Produced by [app.vela.core.data.OverpassLandmarks] (fetched once per driven route from OpenStreetMap /
 * Overpass) and consumed by `RouteGeometry.enrichWithLandmarks`, which folds a single cue into a plain
 * surface-street turn. [name] is the OSM `name` tag (the fetcher requires it, so a cue is always a specific
 * business); [kind] gives the generic noun a language falls back to if it ever needs one.
 */
data class Landmark(val loc: LatLng, val name: String?, val kind: LandmarkKind)

/** Drive-visible landmark categories — each maps to a clean generic noun per language in
 *  `NavStrings.landmarkLead` ("gas station", "pharmacy", …). Kept deliberately small: only the categories a
 *  driver reliably spots from the road make good spoken landmarks. */
enum class LandmarkKind { FUEL, FAST_FOOD, PHARMACY, BANK, CAFE, SUPERMARKET }
