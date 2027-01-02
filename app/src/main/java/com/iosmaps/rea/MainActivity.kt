package com.iosmaps.rea

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.provider.Settings
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.applemaps.map.ConsumerMapController
import com.example.applemaps.map.ConsumerRendererState
import com.example.applemaps.map.MapCoordinate
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.log2

/**
 * Purpose: host the donor Apple web map behind the recent native iOS-styled main screen.
 * Invocation: Maps Web launcher; Directions GO opens the donor Vela navigation inside this app.
 * Contract: one persistent WebView per Activity; existing location/weather ownership is retained.
 * Apple coordinate identities are separate from Google REST search IDs. No Google map/navigation SDK.
 * Visual: unchanged native sheets and buttons over Apple's map; loading/error offers explicit Reload.
 * Traffic and pitch are unsupported by this donor browse renderer and explain that on tap.
 * Verification: source and Kotlin syntax only; no Android build or device UI run authorized.
 */
@dagger.hilt.android.AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @javax.inject.Inject lateinit var navigationDataSource: app.vela.core.data.MapDataSource
    private lateinit var map: ConsumerMapController
    private lateinit var mapHost: FrameLayout
    private var mapMode by mutableStateOf(MapMode.Explore)
    private var searchResetGeneration by mutableStateOf(0L)
    private var labelsOn by mutableStateOf(true)
    private var locationState by mutableStateOf(LocationState.Off)
    private var weather by mutableStateOf<WeatherNow?>(null)
    private var weatherAt: MapCoordinate? = null
    private var weatherGeneration = 0L
    private var weatherDisposed = false
    private val userPositionCache by lazy { UserPositionCache(applicationContext) }
    private val cachedUserProvider: () -> Pair<Double, Double>? = { userPositionCache.position }
    private val directionsLocationOwner = Any()
    private var returningFromLocationSettings = false
    private var homeInset = 0
    private var directionsInset: Int? = null
    private var routeOrder = emptyList<Int>()

    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        userPositionCache.refreshPermission()
        if (result.values.any { it }) centerOnUser()
    }

    /** First start: Android asks for everything the app needs in one go, one window after the other (owner 2026-12-28): location, nearby devices
     * (tunnel beacons), notifications (next turn). Only what is missing; refused = the app works on without it. */
    private val firstPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        DiagLog.post("first start permissions=$r")
        if (r.isEmpty()) return@registerForActivityResult   // another window was open: asked at the next start
        getSharedPreferences("first-start", MODE_PRIVATE).edit().putBoolean("asked", true).apply()
        userPositionCache.refreshPermission()
        TunnelBeacons.permissionAnswered()
        if (r[Manifest.permission.ACCESS_COARSE_LOCATION] == true) centerOnUser()
    }
    private fun askAtFirstStart() {
        if (getSharedPreferences("first-start", MODE_PRIVATE).getBoolean("asked", false)) return
        var ask = TunnelBeacons.needed(this)
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            ask += Manifest.permission.POST_NOTIFICATIONS
        if (ask.isNotEmpty()) firstPermissions.launch(ask)
    }

    /** Updater: Android's installer for a downloaded build; its result ends the updater's hold on the file. */
    private val updateInstaller = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { Updater.installerReturned(this) }
    internal fun launchUpdateInstaller(intent: Intent) { updateInstaller.launch(intent) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Directions.bindDataSource(navigationDataSource)
        enableEdgeToEdge()
        DevFlags.load(this); RecentSearches.load(this); PlaceSearch.init(this)
        FavouritePlaces.load(this); PlaceCollections.load(this)
        map = ConsumerMapController(this)
        mapHost = FrameLayout(this)
        bindDirectionsLocation()
        map.bind(
            onSelected = { selected ->
                val favourite = FavouritePlaces.items.firstOrNull { it.id == selected.id }
                val result = PlaceSearch.results.firstOrNull { it.id == selected.id }
                if (favourite != null) PlaceSearch.openMapPlace(favourite)
                else if (result != null) PlaceSearch.select(result)
                else if (selected.id.startsWith("I")) PlaceSearch.openPlaceId(selected.id)
                else selectApplePlace(selected.coordinate, selected.title)
            },
            onLongPress = { selectApplePlace(it, "Marked Location") },
            onGesture = {
                if (PlaceSearch.results.isNotEmpty()) MapChromeState.showSearchHere = true
                if (locationState != LocationState.Off) {
                    locationState = LocationState.Off
                    MapChromeState.showRecenter = true
                }
            },
        )
        map.onCameraChanged = { center, distance, rotation ->
            val zoom = log2(40_000_000.0 * cos(Math.toRadians(center.latitude)).coerceAtLeast(0.2) / distance.coerceAtLeast(1.0)).toFloat()
            if (zoom != MapChromeState.zoom) MapChromeState.zoomTick++
            MapChromeState.zoom = zoom
            MapChromeState.bearing = ((360.0 - rotation) % 360.0).toFloat()
            MapChromeState.latitude = center.latitude; MapChromeState.longitude = center.longitude
            refreshWeather(center)
            snapshotGlass(center, zoom)
            if (PlaceSearch.selectedId == null) PlaceSearch.userProvider()?.let { (lat, lon) -> LookAroundState.prefetch(lat, lon) }
        }
        map.onRouteSelected = { index -> routeOrder.getOrNull(index)?.let(Directions::select) }
        MapChromeState.buildings = false; MapChromeState.tilt = 0f
        MapChromeState.onCompassTap = { map.centerOn(map.center(), rotation = 0.0) }
        // Purpose/Invocation: the 2D/3D button toggles our custom buildings, starting off.
        // Contract: update intent immediately so rapid taps reverse it; pitch reports cannot re-enable buildings.
        // Visual: retain the existing tilt animation and button labels. Verification: source/parser checks; device pending.
        MapChromeState.onPitchTap = {
            val enabled = !MapChromeState.buildings
            MapChromeState.buildings = enabled
            map.setBuildings3DEnabled(enabled)
            map.setPitch(if (enabled) LiveTune.pitchTiltDeg.toDouble() else 0.0, LiveTune.pitchAnimMs)
        }
        map.onPitchChanged = { deg, patched ->
            MapChromeState.tilt = deg.toFloat()
            if (!patched) {
                MapChromeState.buildings = false
                map.setBuildings3DEnabled(false)
                explain("3D tilt isn't available: Apple's map renderer changed")
            }
        }
        MapChromeState.onRecenterTap = ::onLocationTap
        PlaceSearch.biasProvider = { map.center().let { it.latitude to it.longitude } }
        PlaceSearch.onResultsShown = { places, flyCamera ->
            map.setBrowsePlaces(places.filterNot { PlaceSearch.isDropped(it.id) }) // a dropped pin already has its marker
            if (!flyCamera || places.singleOrNull()?.let { isAirportRowId(it.id) } == true) Unit // a list row: onPlaceSelected moves the map
            else if (places.size == 1) map.centerOn(MapCoordinate(places[0].lat, places[0].lon), zoom = 16.0)
            else if (places.isNotEmpty()) map.fitItems()
        }
        PlaceSearch.onCleared = { map.clearBrowsePlaces(); map.setPin(null, false, Color.Red, null, "") }
        // Purpose/Invocation: in-sheet X/Back deselection must reach the same renderer as full search close.
        // Contract: clear only selection; keep browse/favourite markers. Activity teardown releases this callback.
        // Visual/Verification: map highlight clears; live adapter clear checked, native button path source-reviewed.
        PlaceSearch.onDeselected = { map.setPin(null, false, Color.Red, null, "") }
        PlaceSearch.onPlaceSelected = { place ->
            val coordinate = MapCoordinate(place.lat, place.lon)
            if (isAirportRowId(place.id)) map.centerOn(coordinate, zoom = LiveTune.airportPlaceZoom.toDouble(), exact = true)
            else map.centerOn(coordinate, zoom = 16.0)
            // Purpose/Invocation: card selection retains the map's category marker by place identity.
            // Contract: only an explicit coordinate-only Marked Location uses the red dropped pin (Apple's own, kept selected = large).
            // Visual: no red intermediate marker for a business. Verification: source checks; UI pending.
            val dropped = PlaceSearch.isDropped(place.id)
            map.setPin(coordinate, true, if (dropped) Color.Red else Color(0xFF007AFF), null,
                if (dropped) "Marked Location" else place.name, placeId = if (dropped) null else place.id)
            locationState = LocationState.Off
        }
        Directions.onRoutesChanged = ::drawRoutes
        // Purpose: observe the existing saved store while visible; replay on return without moving camera.
        // Contract: lifecycle cancellation owns collection; renderer retains favourites across page reloads.
        // Visual: persistent star markers. Verification: source/syntax only; device acceptance pending.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                snapshotFlow { FavouritePlaces.items.toList() }.collect { map.setFavouritePlaces(it) }
            }
        }
        applyMapMode()
        setContent {
            MainScreen(
                mapMode = mapMode,
                locationState = locationState,
                searchResetGeneration = searchResetGeneration,
                onMapModeSelected = { mapMode = it; applyMapMode() },
                onLocationTap = ::onLocationTap,
                weather = weather,
                onDirectionsBounds = { bounds ->
                    val origin = IntArray(2); mapHost.getLocationInWindow(origin)
                    directionsInset = bounds?.let { (origin[1] + mapHost.height - it.top).toInt().coerceAtLeast(0) }
                    map.setBottomPadding(directionsInset ?: homeInset)
                },
                onMapLeadingBounds = {},
                trafficOn = false,
                labelsOn = labelsOn,
                onTrafficChange = { explain("Traffic is available in the Vela navigation map") },
                onLabelsChange = {
                    if (mapMode == MapMode.Satellite) { labelsOn = it; applyMapMode() }
                    else explain("The Apple web renderer controls standard-map labels")
                },
                onMapBottomInset = { dp ->
                    homeInset = (dp * resources.displayMetrics.density).toInt()
                    if (directionsInset == null) map.setBottomPadding(homeInset)
                },
            ) {
                Box(Modifier.fillMaxSize()) {
                    AndroidView(factory = { mapHost.also(map::attachTo) }, modifier = Modifier.fillMaxSize())
                    val state by map.state
                    if (state != ConsumerRendererState.Ready) {
                        Column(Modifier.align(Alignment.TopCenter).statusBarsPadding().background(Color.White).padding(12.dp)) {
                            BasicText(if (state is ConsumerRendererState.Error) (state as ConsumerRendererState.Error).let { "${it.title}: ${it.detail}" } else "Loading Apple Maps…")
                            if (state is ConsumerRendererState.Error) BasicText("Reload map", Modifier.clickable { map.reload() }.padding(12.dp))
                        }
                    }
                }
            }
            PlacePhotoGalleryHost()
            UpdateDialog(this@MainActivity) // "Build N is available" pop-up (Updater.kt)
        }
        drawRoutes()
    }

    /** Purpose: convert actual Apple POI/long-press coordinates into the existing native place-card flow.
     * Contract: durable encoded name and coordinate ID; never sent to Google's ID lookup.
     * Visual: native selected place card. Verification: source payload checks only. */
    private fun selectApplePlace(coordinate: MapCoordinate, name: String) {
        val id = "apple:${coordinate.latitude},${coordinate.longitude}:${Uri.encode(name)}"
        PlaceSearch.openMapPlace(PlaceResult(id, name, null, null, coordinate.latitude, coordinate.longitude))
    }

    /** Purpose: map the existing map-mode controls to donor-supported map types.
     * Contract: satellite labels choose hybrid; unsupported layers never show a fake enabled state.
     * Verification: donor method/source checked, device appearance pending. */
    private fun applyMapMode() {
        map.setMapType(if (mapMode == MapMode.Satellite) if (labelsOn) "hybrid" else "satellite" else "standard")
    }

    /** Purpose: show current preview alternatives using the donor's route overlays and time labels.
     * Invocation: Directions changes and initial host binding. Contract: selected route is payload index zero;
     * map label clicks translate back to original indices. No route token enters JavaScript.
     * Visual: selected blue route and grey alternatives above the native sheet. Verification: static only. */
    private fun drawRoutes() {
        val routes = Directions.routes.toList()
        if (Directions.place == null || routes.isEmpty()) { routeOrder = emptyList(); map.clearRoutes(); return }
        routeOrder = routes.indices.sortedBy { if (it == Directions.selected) 0 else 1 }
        val ordered = routeOrder.map(routes::get)
        map.drawRoutes(ordered, ordered.map { durationText(it.seconds) to DistanceUnits.format(it.meters.toDouble()) }, false)
        map.fitItems()
    }

    /** Purpose: feed existing frosted native panels from the new map owner.
     * Invocation: settled camera notification. Contract: no stacked blur jobs; main-thread capture,
     * existing worker blur. Visual: same glass implementation. Verification: capture pixels unverified. */
    private fun snapshotGlass(center: MapCoordinate, zoom: Float) {
        if (!ChromeGlass.mapBlur || GlassBackdrop.snapshotInFlight) return
        val bitmap = map.snapshot() ?: return
        val origin = IntArray(2); mapHost.getLocationInWindow(origin)
        GlassBackdrop.snapshotInFlight = true
        GlassBackdrop.setTransform(Offset.Zero, 1f)
        GlassBackdrop.update(bitmap, Offset(origin[0].toFloat(), origin[1].toFloat()), center, zoom)
    }

    private fun explain(message: String) { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }

    /**
     * Purpose: refresh the weather badge for a new map centre without accepting an older request's reply.
     * Invocation: camera-idle callback; retain the existing 5 km threshold and default-0,0 exclusion.
     * Contract: request generation and UI publication are main-thread-owned; fetch stays on its worker.
     * Only the current generation may publish weather or clear weatherAt on failure. Destroy invalidates all.
     * Visual: no badge layout/timing change; prevents stale weather replacing the newer centre's result.
     * Verification: source ordering and Kotlin syntax checks; runtime response-reordering acceptance pending.
     */
    private fun refreshWeather(t: MapCoordinate) {
        if (weatherDisposed) return
        if (t.latitude == 0.0 && t.longitude == 0.0) return
        weatherAt?.let { p ->
            val d = FloatArray(1); Location.distanceBetween(p.latitude, p.longitude, t.latitude, t.longitude, d)
            if (d[0] < 5000f) return
        }
        weatherAt = t
        val requestGeneration = ++weatherGeneration
        DiagLog.post("weather fetch start")
        Thread {
            val w = WeatherFetch.fetch(t.latitude, t.longitude)
            DiagLog.post("weather result temp=${w?.tempDegrees} code=${w?.weatherCode} aqi=${w?.usAqi}")
            runOnUiThread {
                if (weatherDisposed || requestGeneration != weatherGeneration) return@runOnUiThread
                if (w != null) weather = w else weatherAt = null
            }
        }.start()
    }

    private fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Purpose: connect Directions to the existing cache before map readiness, with no composition service reads.
     * Invocation: onCreate; STARTED observation restarts after Settings and stops with the Activity.
     * Contract: identity-guarded callbacks cannot update or detach a newer Activity's owner; no new GPS service.
     * Visual: loading/permission/no-fix text and explicit Allow location/Settings recovery in Directions.
     * Verification: source and lifecycle ordering review; Android permission/recreation/UI acceptance pending. */
    private fun bindDirectionsLocation() {
        PlaceSearch.userProvider = cachedUserProvider
        Directions.bindLocation(directionsLocationOwner, {
            when (userPositionCache.availability) {
                PositionAvailability.Inactive, PositionAvailability.Loading -> DirectionsStatus.LocationLoading
                PositionAvailability.PermissionRequired -> DirectionsStatus.LocationPermission
                PositionAvailability.Unavailable, PositionAvailability.Ready -> DirectionsStatus.NoLocation
            }
        }, { settings ->
            if (!isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                if (settings) {
                    val target = if (hasLocationPermission()) Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    returningFromLocationSettings = true
                    try { startActivity(target) } catch (_: ActivityNotFoundException) {
                        returningFromLocationSettings = false
                        Toast.makeText(this, "Android Settings couldn't be opened", Toast.LENGTH_LONG).show()
                    }
                } else {
                    userPositionCache.refreshPermission()
                    Directions.locationChanged(directionsLocationOwner)
                    onLocationTap()
                }
            }
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                snapshotFlow { userPositionCache.position to userPositionCache.availability }.collect {
                    Directions.locationChanged(directionsLocationOwner)
                }
            }
        }
    }

    private fun onLocationTap() {
        DiagLog.post("location tap state=${locationState.name} granted=${hasLocationPermission()}")
        if (hasLocationPermission()) centerOnUser()
        else locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }


    @SuppressLint("MissingPermission")
    private fun centerOnUser() {
        if (!hasLocationPermission()) return
        map.setLocationEnabled(true)
        val known = userPositionCache.position ?: map.lastKnownLocation()?.let { it.latitude to it.longitude }
        if (known != null) {
            map.centerOn(MapCoordinate(known.first, known.second), zoom = 15.0)
            locationState = LocationState.Following; MapChromeState.showRecenter = false
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val manager = getSystemService(LocationManager::class.java)
            val provider = manager.getProviders(true).firstOrNull() ?: return
            manager.getCurrentLocation(provider, null, mainExecutor) { location ->
                if (location != null && !isDestroyed) {
                    userPositionCache.accept(location)
                    map.centerOn(MapCoordinate(location.latitude, location.longitude), zoom = 15.0)
                    locationState = LocationState.Following; MapChromeState.showRecenter = false
                }
            }
        }
    }

    /** Purpose: every visible entry opens with the search bar fully collapsed, including warm returns.
     * Invocation: Android onStart before the screen becomes interactive.
     * Contract: reset transient search only; RecentSearches/favourites and Directions remain untouched.
     * Visual: search-only bar, no Recents panel or stale query. Verification: source/syntax; device pending. */
    override fun onStart() {
        super.onStart()
        PlaceSearch.clear()
        searchResetGeneration++
        userPositionCache.start()
        Updater.onOpen(this) // newer GitHub release -> pop-up (Updater.kt)
        askAtFirstStart()
    }
    override fun onResume() {
        super.onResume(); map.onResume()
        if (returningFromLocationSettings) { returningFromLocationSettings = false; userPositionCache.refreshPermission() }
        map.setLocationEnabled(hasLocationPermission())
    }
    override fun onPause() { map.onPause(); super.onPause() }
    override fun onStop() { userPositionCache.stop(); super.onStop() }
    override fun onDestroy() {
        weatherDisposed = true; weatherGeneration++
        if (PlaceSearch.userProvider === cachedUserProvider) {
            PlaceSearch.userProvider = { null }; PlaceSearch.biasProvider = { null }
            PlaceSearch.onResultsShown = { _, _ -> }; PlaceSearch.onPlaceSelected = {}; PlaceSearch.onDeselected = {}; PlaceSearch.onCleared = {}
            Directions.onRoutesChanged = {}
            MapChromeState.onCompassTap = {}; MapChromeState.onPitchTap = {}; MapChromeState.onRecenterTap = {}
        }
        Directions.unbindLocation(directionsLocationOwner)
        userPositionCache.close(); map.destroy(); GlassBackdrop.onImage = {}
        super.onDestroy()
    }
}
