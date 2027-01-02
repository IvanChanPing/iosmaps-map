package com.iosmaps.rea

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Value-only native rows shared by Apple search, cards, history and route-stop selection. */
data class PlaceResult(val id: String, val name: String, val address: String?, val type: String?, val lat: Double, val lon: Double)

data class PlaceSuggestion(val placeId: String?, val main: String, val secondary: String?, val full: String)

/**
 * Purpose: Apple-backed search, suggestions and rich place lookup without an account API key.
 * Invocation: existing search field, map selections, favourites and Directions stop search.
 * Contract: blocking requests run on workers; generation gates UI replies; bounded metadata cache
 * stores source objects, never credentials. Apple IDs remain opaque. Coordinates are a distinct ID kind.
 * Visual: existing native result rows and place cards. Verification: live Apple response plus syntax;
 * Android compilation and rendered behavior remain unverified.
 */
object PlaceSearch {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var generation = 0
    private var lastSearchQuery: String? = null
    private var appCtx: Context? = null
    private val richCache = object : LinkedHashMap<String, com.example.applemaps.map.Place>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, com.example.applemaps.map.Place>?): Boolean = size > 64
    }
    val suggestions = mutableStateListOf<PlaceSuggestion>()
    val results = mutableStateListOf<PlaceResult>()
    var selectedId by mutableStateOf<String?>(null); private set
    var status by mutableStateOf<String?>(null); private set
    var biasProvider: () -> Pair<Double, Double>? = { null }
    var userProvider: () -> Pair<Double, Double>? = { null }
    var onResultsShown: (List<PlaceResult>, flyCamera: Boolean) -> Unit = { _, _ -> }
    var onPlaceSelected: (PlaceResult) -> Unit = {}
    var onDeselected: () -> Unit = {}
    var onCleared: () -> Unit = {}
    val selectedPlace: PlaceResult? get() = selectedId?.let { id -> results.firstOrNull { it.id == id } }

    fun init(context: Context) { appCtx = context.applicationContext }
    /** Purpose/Invocation: X and Back dismiss the native card and the renderer's selected annotation together.
     * Contract: invalidate pending place lookup before notifying the map; retain the result list for returning.
     * Visual: selected highlight disappears while results remain. Verification: map clear tested live;
     * native X/Back callback wiring reviewed, Android UI acceptance separate. */
    fun deselect() { generation++; selectedId = null; status = null; onDeselected() }
    private fun result(id: String, p: com.example.applemaps.map.Place) =
        PlaceResult(id, p.name, p.address.takeIf { it.isNotBlank() }, p.category, p.lat, p.lon)

    /** Purpose: reuse donor Apple search for both suggestion rows and explicit result searches.
     * Invocation: worker-only suggestPlaces/search. Contract: real source IDs/data; null means failed request.
     * Verification: actual /data/search response read, including mapsId.shardedId.placeId. */
    private fun lookup(query: String, near: Pair<Double, Double>): List<PlaceResult>? = try {
        val found = com.example.applemaps.map.AppleBrowseClient.category(query, near.first, near.second)
        found?.places?.map { item ->
            synchronized(richCache) { richCache[item.id] = item.place }
            result(item.id, item.place)
        }
    } catch (e: Exception) { DiagLog.post("Apple search failed ${e.javaClass.simpleName}"); null }

    fun suggestPlaces(query: String, near: Pair<Double, Double>): List<PlaceSuggestion> =
        lookup(query, near).orEmpty().map { PlaceSuggestion(it.id, it.name, it.address, it.name) }

    fun autocomplete(query: String) {
        val q = query.trim()
        if (q == lastSearchQuery) return
        val g = ++generation
        if (q.isEmpty()) { suggestions.clear(); return }
        val near = biasProvider() ?: userProvider() ?: (0.0 to 0.0)
        Thread {
            val list = suggestPlaces(q, near)
            main.post { if (g == generation) { suggestions.clear(); suggestions.addAll(list) } }
        }.start()
    }

    fun searchHere() { lastSearchQuery?.let { search(it, here = true) } }
    fun search(query: String, here: Boolean = false) {
        val q = query.trim(); if (q.isEmpty()) return
        if (!here) appCtx?.let { RecentSearches.add(it, q) }
        val g = ++generation; lastSearchQuery = q
        MapChromeState.showSearchHere = false; selectedId = null; status = "Searching…"
        val near = biasProvider() ?: userProvider() ?: (0.0 to 0.0)
        Thread {
            val list = lookup(q, near)
            main.post {
                if (g != generation) return@post
                suggestions.clear(); results.clear(); results.addAll(list.orEmpty())
                status = when { list == null -> "Search failed"; list.isEmpty() -> "No Results"; else -> null }
                onResultsShown(results.toList(), true)
            }
        }.start()
    }
    fun pickSuggestion(s: PlaceSuggestion) { s.placeId?.let(::openPlaceId) ?: search(s.full) }

    /** Purpose: retrieve Apple's complete place object. Invocation: card worker/stop resolution.
     * Contract: restore donor enrichment for named map selections even when the bridge has no Place ID.
     * A dropped Marked Location gets the address at its point (bare point if Apple has none). The existing Apple client resolves
     * name/coordinates on the worker; failures return null so the card offers Retry, never false Ready.
     * Force bypasses cache for explicit Retry. Visual: rich business card after lookup.
     * Verification: donor selection/repository chain and live Apple response; updated Android UI pending. */
    fun fetchDetails(id: String, force: Boolean = false): com.example.applemaps.map.Place? {
        if (!force) synchronized(richCache) { richCache[id] }?.let { return it }
        val point = applePlace(id)
        return try {
            if (point != null && isDropped(id)) com.example.applemaps.map.ApplePlaceClient.addressAt(point.lat, point.lon)
                .let { it ?: com.example.applemaps.map.Place(point.name, point.name, "", "", point.lat, point.lon) }
                .also { synchronized(richCache) { richCache[id] = it } }
            else com.example.applemaps.map.ApplePlaceClient.lookup(
                point?.name.orEmpty(), point?.lat ?: 0.0, point?.lon ?: 0.0,
                if (point == null) id else null,
            )?.also {
                synchronized(richCache) { richCache[id] = it }
            }
        } catch (e: Exception) { DiagLog.post("Apple details failed ${e.javaClass.simpleName}"); null }
    }
    /** A pin dropped by a long press; its ID keeps "Marked Location" also after [nameDropped] gave it its address. */
    fun isDropped(id: String) = applePlace(id)?.name == "Marked Location"

    /** The address of a dropped pin has arrived: it becomes the name on the card, in Recents, sharing and directions, as on iPhone. */
    fun nameDropped(id: String, found: com.example.applemaps.map.Place) {
        val index = results.indexOfFirst { it.id == id }
        if (index < 0) return
        val named = withAddress(results[index], found)
        if (named == results[index]) return
        results[index] = named
        appCtx?.let { RecentSearches.addPlace(it, named) }
    }

    private fun withAddress(place: PlaceResult, found: com.example.applemaps.map.Place?) =
        if (found == null || !isDropped(place.id) || found.name == "Marked Location") place
        else place.copy(name = found.name, address = found.address.takeIf { it.isNotBlank() }, type = "Marked Location")

    fun resolvePlace(id: String): PlaceResult? = applePlace(id) ?: fetchDetails(id)?.let { result(id, it) }

    fun openPlaceId(id: String) {
        val g = ++generation; status = "Loading place…"
        Thread {
            val p = resolvePlace(id)
            main.post {
                if (g != generation) return@post
                if (p == null) { status = "Place couldn't load"; return@post }
                openMapPlace(p)
            }
        }.start()
    }
    fun openMapPlace(picked: PlaceResult) {
        // A dropped pin opened again (tap on the pin, Recents): its address is already known, so no new details arrive to name it.
        val place = withAddress(picked, synchronized(richCache) { richCache[picked.id] })
        generation++; lastSearchQuery = null
        suggestions.clear(); results.clear(); results.add(place); status = null
        onResultsShown(listOf(place), true); select(place)
    }
    fun applePlace(id: String): PlaceResult? {
        if (!id.startsWith("apple:")) return null
        val parts = id.split(':', limit = 3)
        val pair = parts.getOrNull(1)?.split(',') ?: return null
        val lat = pair.getOrNull(0)?.toDoubleOrNull() ?: return null
        val lon = pair.getOrNull(1)?.toDoubleOrNull() ?: return null
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        return PlaceResult(id, android.net.Uri.decode(parts.getOrNull(2).orEmpty()).ifBlank { "Marked Location" }, null, null, lat, lon)
    }
    fun select(place: PlaceResult) {
        selectedId = place.id
        appCtx?.let { RecentSearches.addPlace(it, place) }
        LookAroundState.prefetch(place.lat, place.lon)
        onPlaceSelected(place)
    }

    // categoryPins: the places of an open airport list are the markers on the map, like search results. The results from before come
    // back when the list closes, unless one of its places was opened (then that place owns the results).
    private var categorySaved: List<PlaceResult>? = null
    private var categoryIds: List<String> = emptyList()
    fun showCategoryPins(list: List<PlaceResult>) {
        if (categorySaved == null) categorySaved = results.toList()
        generation++ // a search reply still on its way must not replace them
        // The airport stays in the results: its card only exists while the selected id is found there.
        val keep = selectedPlace
        val all = if (keep != null && list.none { it.id == keep.id }) listOf(keep) + list else list
        categoryIds = all.map { it.id }
        results.clear(); results.addAll(all)
        onResultsShown(all, true)
    }
    fun clearCategoryPins() {
        val previous = categorySaved ?: return
        categorySaved = null
        if (results.map { it.id } != categoryIds) return                                    // a row was opened
        if (selectedId != null && selectedId != categoryIds.firstOrNull() && selectedId in categoryIds) return   // a marker was tapped
        results.clear(); results.addAll(previous)
        onResultsShown(previous, false)
    }

    fun clear() {
        generation++; lastSearchQuery = null; MapChromeState.showSearchHere = false
        suggestions.clear(); results.clear(); selectedId = null; status = null; onCleared()
    }
}
/**
 * searchResultsList — shown in the card body whenever the search field has text:
 * suggestion rows while typing (magnifier + name + grey address), result rows after a search
 * (pin + name + grey "type · address"), the selected result tinted blue-grey, or a grey status line
 * ("Searching…", "No Results", "Search failed"). Row geometry reuses ExtrasProvisional (not REA-traced).
 */
@Composable
internal fun SearchResultsList() {
    Column(Modifier.fillMaxWidth().padding(horizontal = MapsUiSpacing.contentHorizontalPaddingPoints.dp)) {
        PlaceSearch.status?.let {
            BasicText(it, Modifier.padding(start = 4.dp, top = 8.dp, bottom = 12.dp),
                style = TextStyle(fontFamily = MapsTypography.family, color = Verified_secondaryGray, fontSize = 15.sp))
        }
        val rows: List<Triple<Int, Pair<String, String?>, () -> Unit>> = if (PlaceSearch.results.isNotEmpty()) {
            PlaceSearch.results.map { p ->
                Triple(R.drawable.sf_location_fill, p.name to listOfNotNull(p.type, p.address).joinToString(" · ").ifEmpty { null }, { PlaceSearch.select(p) })
            }
        } else {
            PlaceSearch.suggestions.map { s -> Triple(R.drawable.sf_magnifyingglass, s.main to s.secondary, { PlaceSearch.pickSuggestion(s) }) }
        }
        if (rows.isEmpty()) return@Column
        val selectedIndex = PlaceSearch.results.indexOfFirst { it.id == PlaceSearch.selectedId }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(ExtrasProvisional.groupCorner)).background(ExtrasProvisional.groupColor)) {
            rows.forEachIndexed { i, (icon, text, onTap) ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = ExtrasProvisional.rowHeight + 8.dp)
                        .background(if (i == selectedIndex) Color(0x1F0088FF) else Color.Transparent)
                        .clickable { DiagLog.post("search row tap index=$i"); onTap() }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.width(28.dp), contentAlignment = Alignment.Center) {
                        Image(painterResource(icon), contentDescription = null, modifier = Modifier.height(ExtrasProvisional.rowSymbol), colorFilter = ColorFilter.tint(Color.Black.copy(alpha = 0.56f)))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        BasicText(text.first, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = TextStyle(fontFamily = MapsTypography.family, color = Color.Black, fontSize = ExtrasProvisional.rowTextSize, fontWeight = FontWeight.Medium))
                        text.second?.let {
                            BasicText(it, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = TextStyle(fontFamily = MapsTypography.family, color = Verified_secondaryGray, fontSize = 13.sp))
                        }
                    }
                }
                if (i < rows.lastIndex) Box(Modifier.fillMaxWidth().padding(start = 52.dp).height(0.5.dp).background(ExtrasProvisional.dividerColor))
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** systemGray, mirrored from MainScreen's file-private Verified (H05). */
internal val Verified_secondaryGray = Color(0xFF8E8E93)
