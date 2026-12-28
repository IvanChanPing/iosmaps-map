package com.iosmaps.rea

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.applemaps.map.AirportDetails
import com.example.applemaps.map.Place
import com.example.applemaps.map.PlaceAccessPoint
import com.example.applemaps.map.PlaceAmenity
import com.example.applemaps.map.RatingCategory
import com.example.applemaps.map.RelatedPlace
import com.example.applemaps.ui.GalleryPhoto
import com.example.applemaps.ui.PhotoGalleryViewer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Purpose: retain the exact photo selection independently of the place card's scroll state.
 * Invocation: native thumbnail taps. Contract: metadata snapshots only; Coil owns bounded image caching.
 * Visual: donor fullscreen swipe/pinch/pan viewer with source attribution. Verification: source/syntax only. */
object PlacePhotoGallery {
    data class Request(val photos: List<GalleryPhoto>, val index: Int)
    var request by mutableStateOf<Request?>(null); private set
    const val TRANSITION_MS = 250
    fun photos(place: Place): List<GalleryPhoto> {
        val albums = place.photoAlbums.flatMap { it.photos }.map {
            GalleryPhoto(it.url, it.author ?: it.caption, it.actionUri, it.provider)
        }
        val others = place.photoUrls.mapIndexed { i, url -> GalleryPhoto(url, attributionUrl = place.photoAttributionUrls.getOrNull(i)) }
        return (albums + others).distinctBy { it.url }
    }
    fun open(photos: List<GalleryPhoto>, index: Int) {
        if (photos.isNotEmpty()) request = Request(photos.toList(), index.coerceIn(photos.indices))
    }
    fun closed(owner: Request) { if (request === owner) request = null }
}

/** Purpose/Visual: scale-and-fade opening and closing of the dark full-screen photo viewer.
 * Invocation: MainActivity hosts once; Done and Android Back share this exit.
 * Contract: explicit tween; retain content until exit completes; stale closes cannot clear newer requests.
 * Verification: syntax/static only; actual window layering, animation and gestures remain device-unverified. */
@Composable
fun PlacePhotoGalleryHost() {
    val request = PlacePhotoGallery.request ?: return
    val scope = rememberCoroutineScope()
    var shown by remember(request) { mutableStateOf(false) }
    var closing by remember(request) { mutableStateOf(false) }
    LaunchedEffect(request) { shown = true }
    val close: () -> Unit = {
        if (!closing) {
            closing = true; shown = false
            scope.launch { delay(PlacePhotoGallery.TRANSITION_MS.toLong()); PlacePhotoGallery.closed(request) }
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false, dismissOnClickOutside = false)) {
        AnimatedVisibility(visible = shown,
            enter = fadeIn(tween(PlacePhotoGallery.TRANSITION_MS)) + scaleIn(tween(PlacePhotoGallery.TRANSITION_MS), initialScale = 0.92f),
            exit = fadeOut(tween(PlacePhotoGallery.TRANSITION_MS)) + scaleOut(tween(PlacePhotoGallery.TRANSITION_MS), targetScale = 0.92f)) {
            Box(Modifier.fillMaxSize()) { PhotoGalleryViewer(request.photos, request.index, close) }
        }
    }
}

/** What [PlaceSheet] needs from this app: day or night, card background, picture loader, map icon and search of a related place. */
internal val sheetNight: Boolean get() = false
internal val sheetPanel: Color get() = Color(PlaceSheetTune.panelLight)
@Composable internal fun SheetImage(url: String, modifier: Modifier, scale: ContentScale) = coil.compose.AsyncImage(url, null, modifier, contentScale = scale)
internal fun relatedBadge(p: RelatedPlace): Int = PoiBadges[p.poiType] ?: R.drawable.ios_poi_generic
internal fun openRelated(p: RelatedPlace) = PlaceSearch.openPlaceId(p.id)

/** The sections below the photos, in the order of the iPhone card. They are drawn by PlaceSheet.kt with the sizes of the real card
 * (2026-12-28); this file keeps the photo viewer, the airport parts and the source line. A section without data is not shown. */
@Composable
internal fun ApplePlaceSections(place: Place, onDirections: () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().padding(horizontal = PlaceSheetTune.sideMarginDp.dp), verticalArrangement = Arrangement.spacedBy(PlaceSheetTune.sectionGapDp.dp)) {
        place.description?.let { SheetAbout(it, place.aboutAttribution?.text, place.aboutAttribution?.uri) }
        if (place.ratingCategories.size > 1) RatingsBox(place.ratingCategories)
        if (sheetHasOpinions(place)) SheetOpinions(place)
        val amenities = place.amenityDetails.ifEmpty { place.amenities.map(::PlaceAmenity) }
        if (amenities.isNotEmpty()) SheetAmenities(amenities, place.amenityVisibleCount)
        sheetActions(place, orderOnTop = true).takeIf { it.isNotEmpty() }?.let { SheetActions(it) }
        if (place.guides.isNotEmpty()) SheetGuides(place.guides)
        place.airportDetails?.let { AirportDirectory(it) }
        if (place.relatedPlaces.isNotEmpty()) SheetRelated(place.relatedPlaces)
        if (place.hours != null || place.weeklyHours.isNotEmpty()) SheetHours(place)
        if (place.website != null || place.phone != null || place.address.isNotBlank()) SheetDetails(place, onDirections)
        SheetBottomButtons(place, showClaim = true)
        SourceLine(place)
    }
}

/** Several Apple ratings (Overall, Customer Service, ...): one row each in a white box. */
@Composable
private fun RatingsBox(rows: List<RatingCategory>) = Column {
    SheetTitle("Ratings")
    SheetBox {
        rows.forEachIndexed { i, r ->
            if (i > 0) PlatterDivider()
            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                BasicText(r.title, style = platterBody(20f))
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Glyph(R.drawable.sheet_thumbsup, 16f, PlatterMuted)
                    BasicText(" ${(r.score * 100).roundToInt()}%", style = platterBody(17f).copy(fontWeight = FontWeight.SemiBold))
                    r.count?.let { BasicText(" · $it ratings", style = platterBody(17f, PlatterMuted)) }
                }
            }
        }
    }
}

private val PlatterText = Color(0xFF1D1D1F)
private val PlatterMuted = Color(0xFF6E6E73)
private val PlatterLink = Color(0xFF007AFF)
private val PlatterLine = Color(0xFFE8E8ED)      // original borderMuted
private val PlatterCircle = Color(0xFFE5E5EA)    // original icon circles

private fun platterBody(size: Float = LiveTune.platterBodySize, color: Color = PlatterText) =
    TextStyle(fontFamily = MapsTypography.family, fontSize = size.sp, color = color)

@Composable
private fun PlatterTitle(title: String) {
    BasicText(title, Modifier.padding(top = 10.dp, bottom = 2.dp), style = TextStyle(fontFamily = MapsTypography.family,
        fontSize = LiveTune.platterTitleSize.sp, fontWeight = FontWeight.Bold, color = PlatterText))
}

@Composable
private fun Platter(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(LiveTune.platterCorner.dp))
        .background(Color.White.copy(alpha = LiveTune.platterAlpha)).padding(LiveTune.platterPad.dp), content = content)
}

@Composable
private fun PlatterDivider(thickness: Float = 1f) {
    Box(Modifier.fillMaxWidth().height(thickness.dp).background(PlatterLine))
}

@Composable
private fun Glyph(icon: Int, size: Float, tint: Color, modifier: Modifier = Modifier) {
    Image(painterResource(icon), null, modifier.size(size.dp), colorFilter = ColorFilter.tint(tint))
}

private fun airportIcon(label: String): Int = when (label.lowercase()) {
    "bag claims" -> R.drawable.ic_bag_fill
    "food", "drinks" -> R.drawable.ic_fork_knife
    "shops" -> R.drawable.ic_bag
    "restrooms" -> R.drawable.ic_restroomsfamilyrestroom
    else -> R.drawable.ic_building_2_fill
}

/** Original Airport Directory: title with code, category chips, Terminals / Airlines / Venue Information panels. */
@Composable
private fun AirportDirectory(d: AirportDetails) {
    var airlinesExpanded by remember(d) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PlatterTitle(listOfNotNull("Airport Directory", d.code).joinToString(" · "))
        if (d.browseCategories.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            d.browseCategories.forEach { c ->
                Row(Modifier.clip(RoundedCornerShape(14.dp)).background(Color.White).clickable { PlaceSearch.search(c.query) }
                    .padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                    Glyph(airportIcon(c.label), 18f, PlatterLink)
                    Spacer(Modifier.width(8.dp))
                    BasicText(c.label, style = platterBody(15f).copy(fontWeight = FontWeight.SemiBold))
                }
            }
        }
        if (d.terminals.isNotEmpty()) Column {
            PlatterTitle("Terminals")
            Platter {
                d.terminals.forEachIndexed { i, t ->
                    if (i > 0) PlatterDivider(0.5f)
                    Column(Modifier.padding(vertical = 8.dp)) {
                        BasicText(t.name, style = platterBody().copy(fontWeight = FontWeight.SemiBold))
                        if (t.levels.isNotEmpty()) BasicText(t.levels.joinToString(" · "), style = platterBody(14f, PlatterMuted).copy(lineHeight = 18.sp))
                    }
                }
            }
        }
        if (d.airlines.isNotEmpty()) Column {
            PlatterTitle("Airlines")
            Platter {
                (if (airlinesExpanded) d.airlines else d.airlines.take(5)).forEach { BasicText(it, Modifier.padding(vertical = 5.dp), style = platterBody()) }
                if (d.airlines.size > 5) BasicText(if (airlinesExpanded) "Less" else "More",
                    Modifier.clickable { airlinesExpanded = !airlinesExpanded }.padding(top = 8.dp), style = platterBody(color = PlatterLink))
            }
        }
        if (d.accessPoints.isNotEmpty() || d.elevationMeters != null) Column {
            PlatterTitle("Venue Information")
            Platter {
                val walking = d.accessPoints.count(PlaceAccessPoint::walking)
                val driving = d.accessPoints.count(PlaceAccessPoint::driving)
                if (walking > 0) BasicText("$walking walking entrances", Modifier.padding(vertical = 4.dp), style = platterBody())
                if (driving > 0) BasicText("$driving driving entrances", Modifier.padding(vertical = 4.dp), style = platterBody())
                d.elevationMeters?.let { BasicText(String.format(java.util.Locale.US, "Elevation · %.1f m", it), Modifier.padding(vertical = 4.dp), style = platterBody()) }
            }
        }
    }
}

/** Original bottom line: small grey "Google Maps · source · source" (links blue), plus the Apple Maps place link. */
@Composable
private fun SourceLine(place: Place) {
    val uri = LocalUriHandler.current
    val parts = buildList {
        if (place.ratingSource == "Google") add("Google Maps" to null)
        place.dataAttributions.forEach { add(it.text to it.uri) }
        add("Apple Maps place information" to "https://maps.apple.com/place?coordinate=${place.lat},${place.lon}")
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 10.dp)) {
        parts.forEachIndexed { i, (text, url) ->
            if (i > 0) BasicText(" · ", style = platterBody(12f, PlatterMuted))
            val link = url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
            BasicText(text, if (link == null) Modifier else Modifier.clickable { runCatching { uri.openUri(link) } },
                style = platterBody(12f, if (link == null) PlatterMuted else PlatterLink))
        }
    }
}

@Composable
private fun Credit(text: String, url: String?, modifier: Modifier = Modifier, size: Float = 14f, linkColor: Color = ChromeGlass.blue) {
    val uri = LocalUriHandler.current
    val context = LocalContext.current
    val allowed = url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
    BasicText(text, modifier.fillMaxWidth().then(if (allowed == null) Modifier else Modifier.clickable {
        try { uri.openUri(allowed) } catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(context, "No app can open this link", android.widget.Toast.LENGTH_SHORT).show()
        }
    }).padding(vertical = 6.dp), style = TextStyle(fontFamily = MapsTypography.family, fontSize = size.sp,
        color = if (allowed == null) ChromeGlass.gray else linkColor))
}
