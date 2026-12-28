package com.iosmaps.rea

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Purpose: native Directions sheet with Apple stop search and Vela's existing keyless route provider.
 * Invocation: place-card Directions, mode/stop changes and Retry; GO opens Vela in the same app.
 * Contract: coordinates cross the provider boundary, never Apple IDs or personal API keys.
 * Stop ordering, generation guards, retained closing content and location recovery are unchanged.
 * Visual: mode capsule, reorderable stops, route alternatives and green GO buttons.
 * Verification: source/syntax and provider contract review; Android build and real handoff pending.
 */
data class Stop(val name: String, val placeId: String?, val uid: Long = nextStopUid++) // placeId null = Your Location
private var nextStopUid = 1L
enum class TravelMode(val api: String?, val icon: Int, val label: String) {
    Drive("DRIVE", R.drawable.sf_car_fill, "Drive"),
    Walk("WALK", R.drawable.sf_figure_walk, "Walk"),
    Cycle("BICYCLE", R.drawable.sf_bicycle, "Cycle"),
    Transit("TRANSIT", R.drawable.sf_tram_fill, "Transit"),
    Ride(null, R.drawable.sf_figure_wave, "Ride"),
}

/** Purpose: carry preview geometry and the originating location snapshot.
 * Invocation: Routes parsing, route row GO. Contract: legacy tokens stay in memory, never diagnostics or Vela;
 * userPosition is the request's coordinate snapshot for any reordered Your Location stop, not a new fix.
 * Vela calculates its own guidance route. Verification: source handoff review; runtime pending. */
data class RouteOption(val seconds: Long, val meters: Int, val description: String?, val points: List<Pair<Double, Double>>, val routeToken: String?, val userPosition: Pair<Double, Double>?)

/**
 * Purpose: distinguish request outcomes without interpreting display strings as control state.
 * Invocation: fetch/close publish this value; DirectionsPresentation retains it during panel exit.
 * Contract: null messages mean idle/ready only; missing location does not diagnose denied permission.
 * Retry is available for failed/empty requests and a missing fix, never while loading or unsupported.
 * Permission recovery is explicit; loading is not an error and never requests permission automatically.
 * Visual: existing grey status line, with a blue Retry action below recoverable outcomes.
 * Verification: source review only; Android compilation and real retry/exit acceptance remain pending.
 */
enum class DirectionsStatus(val message: String?, val canRetry: Boolean = false) {
    Idle(null),
    Loading("Finding routes…"),
    LocationLoading("Finding your location…"),
    LocationPermission("Allow location access to get directions from your location"),
    NoLocation("Your location isn't available yet", true),
    Failed("Directions failed", true),
    Empty("No routes", true),
    Ready(null),
    RideUnavailable("Ride booking isn't available"),
    TransitStopsUnavailable("Stops aren't available for Transit"),
}

/**
 * Purpose: stable Directions content during exit after logical requests have been cancelled.
 * Invocation: presentation() copies live lists; close() retains the final value for the sliding panel.
 * Contract: value objects and copied lists only; no mutable state-list aliases or request ownership.
 * Visual: destination, modes, stops, search suggestions, status and route rows remain until exit completes.
 * Verification: source/syntax review only; interrupted close/reopen and rendered exit remain unverified.
 */
data class DirectionsPresentation(
    val place: PlaceResult, val mode: TravelMode, val routes: List<RouteOption>, val selected: Int,
    val status: DirectionsStatus, val stops: List<Stop>, val addingStop: Boolean, val suggestions: List<PlaceSuggestion>,
)

object Directions {
    @Volatile private var dataSource: app.vela.core.data.MapDataSource? = null
    /** Purpose: use the same app-scoped keyless provider as Vela guidance. Invocation: host onCreate.
     * Contract: provider contains no Activity or user API key. Verification: source binding only. */
    fun bindDataSource(provider: app.vela.core.data.MapDataSource) { dataSource = provider }
    var place by mutableStateOf<PlaceResult?>(null); private set
    var mode by mutableStateOf(TravelMode.Drive); private set
    val routes = mutableStateListOf<RouteOption>()
    var selected by mutableStateOf(0); private set
    var status by mutableStateOf(DirectionsStatus.Idle); private set
    val stops = mutableStateListOf<Stop>()
    var addingStop by mutableStateOf(false); private set
    val stopSuggestions = mutableStateListOf<PlaceSuggestion>()
    private var suggestGen = 0
    /** MainActivity redraws route lines + camera whenever routes / selection / open state change. */
    var onRoutesChanged: () -> Unit = {}
    private var gen = 0
    private val main = Handler(Looper.getMainLooper())
    private var closedPresentation by mutableStateOf<DirectionsPresentation?>(null)
    private var locationOwner: Any? = null
    private var locationStatus: () -> DirectionsStatus = { DirectionsStatus.NoLocation }
    private var recoverLocation: (Boolean) -> Unit = {}

    /** Purpose: bind existing foreground location/permission recovery without retaining obsolete Activities.
     * Invocation: MainActivity onCreate/onDestroy and STARTED cache observer.
     * Contract: opaque identity protects replacement/unbind; provider reads memory only, actions run on main.
     * Verification: source ownership review; recreation/permission and real UI acceptance pending. */
    internal fun bindLocation(owner: Any, statusProvider: () -> DirectionsStatus, recovery: (Boolean) -> Unit) {
        locationOwner = owner; locationStatus = statusProvider; recoverLocation = recovery
    }
    internal fun unbindLocation(owner: Any) {
        if (locationOwner !== owner) return
        locationOwner = null; locationStatus = { DirectionsStatus.NoLocation }; recoverLocation = {}
    }
    private fun waitingForLocation() = status == DirectionsStatus.NoLocation ||
        status == DirectionsStatus.LocationLoading || status == DirectionsStatus.LocationPermission

    /** Purpose: resume one waiting origin once a fix arrives, without rerouting on every GPS update.
     * Invocation: current MainActivity's lifecycle-bound cache observation.
     * Contract: only waiting states participate; fetch synchronously leaves them before launching work.
     * Close, route errors, ready routes and unsupported modes never auto-retry.
     * Verification: source guards reviewed; delayed seed/close/reopen runtime acceptance pending. */
    internal fun locationChanged(owner: Any) {
        if (locationOwner !== owner || place == null || !waitingForLocation()) return
        if (PlaceSearch.userProvider() != null) fetch() else status = locationStatus()
    }
    /** Purpose/Visual: blue Allow location/Retry/Settings actions invoke the current Activity's existing UI flow.
     * Invocation: DirectionsPanel. Contract: closed/loading sessions reject stale taps; no background prompt.
     * Verification: source action/state guards reviewed; actual permission/settings UI acceptance pending. */
    fun requestLocationRecovery(settings: Boolean = false) {
        if (place != null && (status == DirectionsStatus.NoLocation || status == DirectionsStatus.LocationPermission)) recoverLocation(settings)
    }

    /** Purpose: supply live or retained exit content. Invocation: MainScreen composition and close().
     * Contract: copies each mutable list while open; after close returns the captured immutable presentation.
     * Verification: caller/read ordering reviewed; runtime transition acceptance pending. */
    fun presentation(): DirectionsPresentation? = place?.let {
        DirectionsPresentation(it, mode, routes.toList(), selected, status, stops.toList(), addingStop, stopSuggestions.toList())
    } ?: closedPresentation

    /** Purpose: release completed exit content. Invocation: AnimatedVisibility content disposal.
     * Contract: an interrupted exit must not clear a newly open session; logical place is authoritative.
     * Verification: source guard reviewed; rapid reopen acceptance pending. */
    fun releaseClosedPresentation() { if (place == null) closedPresentation = null }

    fun open(p: PlaceResult) {
        closedPresentation = null
        DiagLog.post("dir open"); place = p; mode = TravelMode.Drive
        stops.clear(); stops.add(Stop("Your Location", null)); stops.add(Stop(p.name, p.id)); endAddStop(); fetch()
    }
    /** Purpose: cancel logical Directions immediately while preserving its outgoing appearance.
     * Invocation: explicit Close/Back. Contract: capture before any clears; repeated close keeps that value.
     * Visual: route rows/status/stops remain during the existing slide-out, without delaying cancellation.
     * Verification: source ordering reviewed; rendered exit pending. */
    fun close() {
        closedPresentation = presentation()
        DiagLog.post("dir close"); gen++; place = null; routes.clear(); status = DirectionsStatus.Idle; endAddStop(); onRoutesChanged()
    }

    fun beginAddStop() { DiagLog.post("dir addStop begin"); addingStop = true; stopSuggestions.clear() }
    fun endAddStop() { suggestGen++; addingStop = false; stopSuggestions.clear() }
    fun addStop(s: PlaceSuggestion) {
        val id = s.placeId ?: return
        stops.add(Stop(s.main, id)); DiagLog.post("dir addStop n=${stops.size}"); endAddStop(); fetch()
    }
    fun removeStop(uid: Long) {
        if (stops.size <= 2) return
        stops.removeAll { it.uid == uid }; DiagLog.post("dir removeStop n=${stops.size}"); fetch()
    }
    fun moveStop(from: Int, to: Int) {
        if (from !in stops.indices || to !in stops.indices || from == to) return
        stops.add(to, stops.removeAt(from)); DiagLog.post("dir moveStop $from->$to"); fetch()
    }

    /** Add Stop search: Places autocomplete (same contract as PlaceSearch.autocomplete), debounced 250 ms. */
    fun suggestStops(query: String) {
        val g = ++suggestGen
        val q = query.trim()
        if (q.isEmpty()) { stopSuggestions.clear(); return }
        main.postDelayed({
            if (g != suggestGen) return@postDelayed
            Thread {
                val list = autocomplete(q)
                main.post { if (g == suggestGen) { stopSuggestions.clear(); stopSuggestions.addAll(list.take(5)) } }
            }.start()
        }, 250)
    }

    /** Purpose: reuse Apple stop search. Invocation: debounced worker; no personal API credentials.
     * Verification: donor live search contract and source wiring. */
    private fun autocomplete(q: String): List<PlaceSuggestion> =
        PlaceSearch.suggestPlaces(q, PlaceSearch.biasProvider() ?: PlaceSearch.userProvider() ?: (0.0 to 0.0))
    fun chooseMode(m: TravelMode) { if (m != mode) { mode = m; DiagLog.post("dir mode ${m.name}"); fetch() } }
    fun select(i: Int) { if (i in routes.indices && i != selected) { selected = i; DiagLog.post("dir select $i"); onRoutesChanged() } }

    /** Purpose: retry the current mode/stops without toggling modes. Invocation: blue Retry action.
     * Contract: main-thread state gate rejects loading, unsupported and closed sessions; fetch owns generation.
     * Verification: source paths reviewed; duplicate taps, delayed replies and close/reopen UI unverified. */
    fun retry() {
        if (place == null || !status.canRetry) return
        if (status == DirectionsStatus.NoLocation && PlaceSearch.userProvider() == null) requestLocationRecovery()
        else fetch()
    }

    /** Purpose: obtain fresh alternatives/tokens for the next trip. Invocation: navigation Activity result.
     * Contract: reuse fetch's generation, location and worker ownership; closed Directions stays closed.
     * Visual: existing Finding routes state then new choices; no automatic launch or guessed alternative.
     * Verification: Activity Result contract/source review; return/recreation UI acceptance pending. */
    fun navigationReturned() { if (place != null) fetch() }

    /** Purpose: publish typed route state through the existing request owner. Invocation: open, stops, mode, Retry.
     * Contract: loading is set before starting work; generation rejects superseded replies, including after close.
     * Missing location uses the bound cache's loading/permission/no-fix state; no service read occurs here.
     * Verification: source ordering reviewed; no Android compilation or runtime request test. */
    private fun fetch() {
        val p = place ?: return
        val g = ++gen
        routes.clear(); selected = 0; onRoutesChanged()
        val api = mode.api ?: run { status = DirectionsStatus.RideUnavailable; return }
        if (api == "TRANSIT" && stops.size > 2) { status = DirectionsStatus.TransitStopsUnavailable; DiagLog.post("dir transit with stops"); return }
        val snapshot = stops.toList()
        val from = PlaceSearch.userProvider()
        if (from == null && snapshot.any { it.placeId == null }) { status = locationStatus(); DiagLog.post("dir no location"); return }
        status = DirectionsStatus.Loading
        Thread {
            val list = compute(from, snapshot, api)
            main.post {
                if (g != gen) return@post
                routes.clear(); routes.addAll(list.orEmpty())
                status = when { list == null -> DirectionsStatus.Failed; list.isEmpty() -> DirectionsStatus.Empty; else -> DirectionsStatus.Ready }
                DiagLog.post("dir routes mode=$api n=${list?.size}")
                onRoutesChanged()
            }
        }.start()
    }

    /** Purpose: reuse Vela's keyless routing seam for the native preview as well as guidance.
     * Invocation: fetch worker. Contract: resolve all Apple stop IDs to real coordinates first; fail
     * the whole request if any stop cannot resolve, never drop a waypoint. Provider is app-scoped;
     * no Activity retained. No user API key, fabricated route, or cross-provider place ID.
     * Verification: existing MapDataSource contract/source; Android network/UI still pending. */
    private fun compute(from: Pair<Double, Double>?, stops: List<Stop>, api: String): List<RouteOption>? {
        val provider = dataSource ?: return null
        if (stops.size < 2) return emptyList()
        val points = stops.map { stop ->
            val coordinate = if (stop.placeId == null) from else PlaceSearch.resolvePlace(stop.placeId)?.let { it.lat to it.lon }
            coordinate?.let { app.vela.core.model.LatLng(it.first, it.second) } ?: return null
        }
        val travelMode = when (api) {
            "DRIVE" -> app.vela.core.model.TravelMode.DRIVE
            "WALK" -> app.vela.core.model.TravelMode.WALK
            "BICYCLE" -> app.vela.core.model.TravelMode.BICYCLE
            "TRANSIT" -> app.vela.core.model.TravelMode.TRANSIT
            else -> return emptyList()
        }
        return try {
            kotlinx.coroutines.runBlocking {
                provider.directions(points.first(), points.last(), travelMode, points.drop(1).dropLast(1))
            }.map { route ->
                RouteOption((route.durationInTrafficSeconds ?: route.durationSeconds).toLong(),
                    route.distanceMeters.toInt(), route.summary, route.polyline.map { it.lat to it.lng }, null, from)
            }
        } catch (error: Exception) {
            DiagLog.post("keyless directions failed ${error.javaClass.simpleName}"); null
        }
    }

    /** Google encoded-polyline decoder (precision 5). */
    fun decode(enc: String): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        var i = 0; var lat = 0; var lng = 0
        while (i < enc.length) {
            var shift = 0; var result = 0; var b: Int
            do { b = enc[i++].code - 63; result = result or ((b and 0x1f) shl shift); shift += 5 } while (b >= 0x20 && i < enc.length)
            lat += if (result and 1 != 0) (result shr 1).inv() else result shr 1
            shift = 0; result = 0
            do { b = enc[i++].code - 63; result = result or ((b and 0x1f) shl shift); shift += 5 } while (b >= 0x20 && i < enc.length)
            lng += if (result and 1 != 0) (result shr 1).inv() else result shr 1
            out += lat / 1e5 to lng / 1e5
        }
        return out
    }
}

private val dirBlue = Color(0xFF0A84FF)
private val dirGray = Color(0xFF6E6E73)
private val dirGroup = Color(0x14767680)
private val dirDivider = Color(0x1F3C3C43)
private val dirGreen = Color(0xFF34C759)

/** Shared route duration text for the Directions row and native on-map time label; rounding unchanged. */
internal fun durationText(s: Long): String {
    val m = ((s + 30) / 60).coerceAtLeast(1)
    return if (m < 60) "$m min" else "${m / 60} hr ${m % 60} min"
}

/**
 * Purpose: render one complete Directions presentation through the floating glass sheet's exit.
 * Invocation: MainScreen AnimatedVisibility passes live or retained presentation.
 * Contract: displayed values come only from presentation; close disables actions, scroll, text and semantics.
 * Visual: same title, mode pills, stops and route rows; closing no longer empties their content early.
 * Recoverable typed status adds blue Retry below the grey message; exit retains it but disables interaction.
 * Location permission shows Allow location / App settings; no fix also offers Location settings.
 * GO uses the existing Activity Result pattern; returning refreshes alternatives before another trip.
 * Verification: source/syntax review only; real touch/focus/accessibility and rendered acceptance pending.
 */
@Composable
internal fun DirectionsPanel(presentation: DirectionsPresentation, interactive: Boolean, modifier: Modifier) {
    val place = presentation.place
    val context = LocalContext.current
    val navigationScope = rememberCoroutineScope()
    var preparingNavigation by remember { mutableStateOf(false) }
    val navigationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        Directions.navigationReturned()
    }
    Column(modifier.then(if (interactive) Modifier else Modifier.clearAndSetSemantics {}).glass(RoundedCornerShape(ChromeGlass.panelCorner), fill = 0.97f) /* near-opaque: nothing behind shows through (user 2026-11-30) */.padding(horizontal = 16.dp, vertical = 14.dp)) {
        // directionsTitleRow — "Directions" large bold left, grey X circle right.
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText("Directions", Modifier.weight(1f), style = TextStyle(fontFamily = MapsTypography.family, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.Black))
            CircleIconButton(R.drawable.sf_xmark, "Close", { if (interactive) Directions.close() }, iconHeight = 13.dp, size = 36.dp)
        }
        Spacer(Modifier.height(12.dp))
        ModeSegment(presentation.mode, interactive)
        Spacer(Modifier.height(12.dp))
        StopsGroup(presentation, interactive)
        Spacer(Modifier.height(12.dp))
        Column(Modifier.verticalScroll(rememberScrollState(), enabled = interactive), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            presentation.status.message?.let { BasicText(it, Modifier.padding(start = 4.dp, top = 4.dp, bottom = 4.dp), style = TextStyle(fontFamily = MapsTypography.family, fontSize = 15.sp, color = dirGray)) }
            if (presentation.status.canRetry) {
                // directionsRetryAction — blue text below the grey status, full-width 48 dp touch target.
                Box(Modifier.fillMaxWidth().height(48.dp).clickable(enabled = interactive, role = Role.Button) { Directions.retry() }.padding(start = 4.dp), contentAlignment = Alignment.CenterStart) {
                    BasicText("Retry", style = TextStyle(fontFamily = MapsTypography.family, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = dirBlue))
                }
            }
            if (presentation.status == DirectionsStatus.LocationPermission) {
                Box(Modifier.fillMaxWidth().height(48.dp).clickable(enabled = interactive, role = Role.Button) { Directions.requestLocationRecovery() }.padding(start = 4.dp), contentAlignment = Alignment.CenterStart) {
                    BasicText("Allow location", style = TextStyle(fontFamily = MapsTypography.family, fontSize = 15.sp, color = dirBlue))
                }
            }
            if (presentation.status == DirectionsStatus.LocationPermission || presentation.status == DirectionsStatus.NoLocation) {
                // locationSettingsAction — blue 48 dp row opens Android's existing permission/location UI.
                Box(Modifier.fillMaxWidth().height(48.dp).clickable(enabled = interactive, role = Role.Button) { Directions.requestLocationRecovery(settings = true) }.padding(start = 4.dp), contentAlignment = Alignment.CenterStart) {
                    BasicText(if (presentation.status == DirectionsStatus.LocationPermission) "App settings" else "Location settings", style = TextStyle(fontFamily = MapsTypography.family, fontSize = 15.sp, color = dirBlue))
                }
            }
            if (preparingNavigation) BasicText("Preparing Vela navigation…")
            presentation.routes.forEachIndexed { i, r ->
                RouteRow(r, selected = i == presentation.selected, onSelect = { if (interactive) Directions.select(i) }, onGo = {
                    if (!interactive || Directions.place == null || Directions.mode != presentation.mode || Directions.routes.none { it === r }) return@RouteRow
                    // Purpose: use the donor Vela screen with real coordinates and all ordered stops.
                    // Contract: resolve IDs off-main; stale/failed preparation never launches a partial trip.
                    // Vela recalculates its own guidance route (Google route tokens are not portable).
                    // Visual: same GO, preparing status, then Vela in the same app. Device verification pending.
                    if (preparingNavigation || presentation.mode == TravelMode.Ride) return@RouteRow
                    val destinationStops = presentation.stops.drop(1)
                    preparingNavigation = true
                    navigationScope.launch {
                        try {
                            val places = withContext(Dispatchers.IO) {
                                destinationStops.map { stop ->
                                    if (stop.placeId == null) r.userPosition?.let { (lat, lon) ->
                                        PlaceResult("", stop.name, null, null, lat, lon)
                                    } else if (stop.placeId == place.id) place
                                    else PlaceSearch.resolvePlace(stop.placeId)
                                }
                            }
                            if (!interactive || Directions.place?.id != place.id || Directions.mode != presentation.mode ||
                                Directions.routes.none { it === r }) return@launch
                            if (places.isEmpty() || places.any { it == null }) {
                                Toast.makeText(context, "A stop location couldn't be resolved. Try again.", Toast.LENGTH_LONG).show()
                                return@launch
                            }
                            val resolved = places.filterNotNull()
                            val last = resolved.last()
                            val mode = if (presentation.mode == TravelMode.Cycle) "Bike" else presentation.mode.name
                            val intent = com.example.applemaps.VelaNavigationActivity.intent(
                                context, com.example.applemaps.map.MapCoordinate(last.lat, last.lon), last.name, mode,
                                stops = resolved.dropLast(1).map { com.example.applemaps.map.MapCoordinate(it.lat, it.lon) to it.name },
                            )
                            Toast.makeText(context, "Vela will calculate guidance from your location", Toast.LENGTH_SHORT).show()
                            navigationLauncher.launch(intent)
                        } finally { preparingNavigation = false }
                    }
                })
            }
        }
    }
}

/**
 * Purpose/Visual: grey mode capsule with a white selected pill, soft shadow and existing 200 ms colour tween.
 * Invocation: DirectionsPanel passes its presentation mode, including during exit.
 * Contract: selection appearance reads the argument; only interactive taps request a live mode change.
 * Foundation selectableGroup/selectable expose mutually exclusive tabs, selected state and disabled exit state;
 * existing icon labels name each tab. Focus alone never changes mode or starts a route request.
 * Verification: source/syntax review; rendered close/reopen and input gating acceptance pending.
 */
@Composable
private fun ModeSegment(mode: TravelMode, interactive: Boolean) {
    Row(Modifier.fillMaxWidth().height(50.dp).clip(CircleShape).background(dirGroup).selectableGroup().padding(4.dp)) {
        TravelMode.entries.forEach { m ->
            val sel = m == mode
            val bg by animateColorAsState(if (sel) Color.White else Color.Transparent, tween(200), label = "modeBg")
            Box(
                Modifier.weight(1f).fillMaxHeight()
                    .then(if (sel) Modifier.shadow(4.dp, CircleShape, clip = false, ambientColor = Color.Black.copy(alpha = 0.12f), spotColor = Color.Black.copy(alpha = 0.20f)) else Modifier)
                    .clip(CircleShape).background(bg).selectable(selected = sel, enabled = interactive, role = Role.Tab) { Directions.chooseMode(m) },
                contentAlignment = Alignment.Center,
            ) {
                Image(painterResource(m.icon), contentDescription = m.label, modifier = Modifier.height(20.dp), colorFilter = ColorFilter.tint(if (sel) Color.Black else dirGray))
            }
        }
    }
}

/**
 * stopsGroup — rounded grey group: one row per stop (Your Location = blue arrow circle, last = red pin dot, middle =
 * orange dot), grey connector dots between the icons, three-line drag handle on each stop row (drag up/down to
 * reorder, the dragged row lifts above the others), long-press a row to remove it; last row = blue "Add Stop" (+ mic),
 * which turns into an inline search field with place suggestions under the group.
 * Contract: reads presentation copies through exit; interactive=false cancels gestures and gates mutations.
 * Invocation: DirectionsPanel. Verification: source/syntax only, rendered transition pending.
 */
@Composable
private fun StopsGroup(presentation: DirectionsPresentation, interactive: Boolean) {
    val rowPx = with(LocalDensity.current) { StopProvisional.rowHeight.toPx() }
    var dragIndex by remember { mutableIntStateOf(-1) }
    var dragDy by remember { mutableFloatStateOf(0f) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(dirGroup)) {
        val stops = presentation.stops
        stops.forEachIndexed { i, stop ->
            key(stop.uid) {
                val dragging = i == dragIndex
                StopRow(
                    icon = { StopIcon(stop, isLast = i == stops.lastIndex) },
                    text = stop.name, textColor = Color.Black,
                    rowModifier = Modifier
                        .zIndex(if (dragging) 1f else 0f)
                        .graphicsLayer { translationY = if (dragging) dragDy else 0f; shadowElevation = if (dragging) 8f else 0f }
                        .background(if (dragging) Color.White else Color.Transparent)
                        .pointerInput(stop.uid, interactive) { if (interactive) detectTapGestures(onLongPress = { Directions.removeStop(stop.uid) }) }
                        .drawBehind { connectorDots(above = i > 0, below = i < stops.lastIndex) },
                    handleModifier = Modifier.pointerInput(stop.uid, interactive) {
                        if (interactive) detectDragGestures(
                            onDragStart = { dragIndex = Directions.stops.indexOfFirst { it.uid == stop.uid }; dragDy = 0f },
                            onDrag = { change, amount -> change.consume(); dragDy += amount.y },
                            onDragEnd = {
                                val from = dragIndex
                                val to = (from + (dragDy / rowPx).roundToInt()).coerceIn(0, Directions.stops.lastIndex)
                                dragIndex = -1; dragDy = 0f
                                Directions.moveStop(from, to)
                            },
                            onDragCancel = { dragIndex = -1; dragDy = 0f },
                        )
                    },
                )
                Box(Modifier.fillMaxWidth().padding(start = 54.dp).height(0.5.dp).background(dirDivider))
            }
        }
        if (presentation.addingStop) AddStopField(interactive)
        else StopRow(
            icon = { Image(painterResource(R.drawable.sf_plus_circle_fill), null, Modifier.size(26.dp), colorFilter = ColorFilter.tint(dirBlue)) },
            text = "Add Stop", textColor = dirBlue, mic = true, showHandle = false, onClick = { if (interactive) Directions.beginAddStop() },
        )
    }
    if (presentation.addingStop && presentation.suggestions.isNotEmpty()) {
        Spacer(Modifier.height(8.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(dirGroup)) {
            presentation.suggestions.forEachIndexed { i, sug ->
                if (i > 0) Box(Modifier.fillMaxWidth().padding(start = 14.dp).height(0.5.dp).background(dirDivider))
                Column(Modifier.fillMaxWidth().clickable(enabled = interactive) { Directions.addStop(sug) }.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    BasicText(sug.main, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(fontFamily = MapsTypography.family, fontSize = 17.sp, color = Color.Black))
                    sug.secondary?.let { BasicText(it, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(fontFamily = MapsTypography.family, fontSize = 14.sp, color = dirGray)) }
                }
            }
        }
    }
}

/** stopRowTuning — row height (drag step) + connector-dot geometry around the 26 dp icon. */
private object StopProvisional {
    val rowHeight = 54.dp
    val iconCenterX = 27.dp // 14 dp row padding + half of the 26 dp icon
    val dotRadius = 1.5.dp
    val dotColor = Color(0x993C3C43)
}

/** connectorDots — two small grey dots above / below the stop icon; adjacent rows' dots form one dotted line. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.connectorDots(above: Boolean, below: Boolean) {
    val x = StopProvisional.iconCenterX.toPx(); val r = StopProvisional.dotRadius.toPx()
    if (above) listOf(4.dp, 9.dp).forEach { drawCircle(StopProvisional.dotColor, r, Offset(x, it.toPx())) }
    if (below) listOf(45.dp, 50.dp).forEach { drawCircle(StopProvisional.dotColor, r, Offset(x, it.toPx())) }
}

/** stopIcon — blue circle + white arrow (Your Location), red circle + white dot (destination), orange circle + white dot (stop). */
@Composable
private fun StopIcon(stop: Stop, isLast: Boolean) {
    if (stop.placeId == null) {
        Box(Modifier.size(26.dp).clip(CircleShape).background(dirBlue), contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.sf_location_fill), null, Modifier.height(13.dp), colorFilter = ColorFilter.tint(Color.White))
        }
    } else {
        Box(Modifier.size(26.dp).clip(CircleShape).background(if (isLast) Color(0xFFFF3B30) else Color(0xFFFF9500)), contentAlignment = Alignment.Center) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(Color.White))
        }
    }
}

/** Purpose/Visual: Add Stop search row with grey +, text field and grey cancel X.
 * Invocation: StopsGroup, including its retained exit. Contract: close disables editing/cancel and releases focus;
 * reopening requests focus again. Verification: source/syntax only; IME and interrupted exit pending. */
@Composable
private fun AddStopField(interactive: Boolean) {
    var text by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(interactive) { if (interactive) focus.requestFocus() else focusManager.clearFocus(force = true) }
    Row(Modifier.fillMaxWidth().height(StopProvisional.rowHeight).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Image(painterResource(R.drawable.sf_plus_circle_fill), null, Modifier.size(26.dp), colorFilter = ColorFilter.tint(dirGray))
        Spacer(Modifier.width(14.dp))
        Box(Modifier.weight(1f)) {
            if (text.isEmpty()) BasicText("Search for a stop", style = TextStyle(fontFamily = MapsTypography.family, fontSize = 17.sp, color = dirGray))
            BasicTextField(
                value = text, onValueChange = { if (interactive) { text = it; Directions.suggestStops(it) } }, singleLine = true,
                enabled = interactive,
                textStyle = TextStyle(fontFamily = MapsTypography.family, fontSize = 17.sp, color = Color.Black),
                cursorBrush = SolidColor(dirBlue), modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        }
        Spacer(Modifier.width(10.dp))
        Image(painterResource(R.drawable.sf_xmark), "Cancel", Modifier.height(12.dp).clickable(enabled = interactive) { Directions.endAddStop() }, colorFilter = ColorFilter.tint(dirGray))
    }
}

@Composable
private fun StopRow(
    icon: @Composable () -> Unit, text: String, textColor: Color, mic: Boolean = false, onClick: (() -> Unit)? = null,
    showHandle: Boolean = true, rowModifier: Modifier = Modifier, handleModifier: Modifier = Modifier,
) {
    Row(
        rowModifier.fillMaxWidth().height(StopProvisional.rowHeight).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon()
        Spacer(Modifier.width(14.dp))
        BasicText(text, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(fontFamily = MapsTypography.family, fontSize = 17.sp, color = textColor))
        if (mic) {
            Image(painterResource(R.drawable.sf_microphone_fill), null, Modifier.height(18.dp), colorFilter = ColorFilter.tint(dirGray))
            Spacer(Modifier.width(16.dp))
        }
        // reorderHandle — three grey lines (line.3.horizontal); drag up/down to reorder (padded touch target).
        if (showHandle) Box(handleModifier.padding(start = 8.dp, top = 12.dp, bottom = 12.dp), contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.sf_line_3_horizontal), null, Modifier.height(10.dp), colorFilter = ColorFilter.tint(Color(0x993C3C43)))
        }
    }
}

/** Purpose/Visual: routeRow shows duration, ETA and shared-policy distance, via-description and green GO.
 * Invocation: DirectionsPanel alternatives. Contract: numeric distanceMeters is converted only for display
 * through DistanceUnits; same units/thresholds as the place card. Selection tint/actions unchanged.
 * Verification: source/syntax review; rendered locale and route acceptance pending. */
/** Purpose/Visual: route row's existing grey selected fill fades over 200 ms, retaining geometry and GO.
 * Invocation: DirectionsPanel selection. Contract: explicit tween changes colour only; callbacks/data unchanged.
 * Verification: source review; Android compilation and rendered selection acceptance pending. */
@Composable
private fun RouteRow(r: RouteOption, selected: Boolean, onSelect: () -> Unit, onGo: () -> Unit) {
    val fill by animateColorAsState(if (selected) dirGroup else Color.Transparent, tween(200), label = "routeSelection")
    val eta = LocalTime.now().plusSeconds(r.seconds).format(DateTimeFormatter.ofPattern("h:mm a"))
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(fill)
            .clickable(onClick = onSelect).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            BasicText(durationText(r.seconds), style = TextStyle(fontFamily = MapsTypography.family, fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Color.Black))
            BasicText("$eta ETA · ${DistanceUnits.format(r.meters.toDouble())}", style = TextStyle(fontFamily = MapsTypography.family, fontSize = 15.sp, color = dirGray))
            r.description?.let { BasicText("Via $it", maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(fontFamily = MapsTypography.family, fontSize = 15.sp, color = dirGray)) }
        }
        Spacer(Modifier.width(12.dp))
        Box(
            Modifier.size(width = 64.dp, height = 48.dp).clip(RoundedCornerShape(12.dp)).background(dirGreen).clickable(onClick = onGo),
            contentAlignment = Alignment.Center,
        ) { BasicText("GO", style = TextStyle(fontFamily = MapsTypography.family, fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Color.White)) }
    }
}
