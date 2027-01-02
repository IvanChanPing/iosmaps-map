package com.example.applemaps.map

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.annotation.DrawableRes
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import com.iosmaps.rea.BuildConfig
import com.iosmaps.rea.R
import com.iosmaps.rea.DiagLog
import com.iosmaps.rea.PlaceResult
import com.iosmaps.rea.RouteOption
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

private const val CONSUMER_URL = "https://maps.apple.com/"

sealed interface ConsumerRendererState {
    data object Loading : ConsumerRendererState
    data object Ready : ConsumerRendererState
    data class Error(val title: String, val detail: String) : ConsumerRendererState
}

data class ConsumerSelectedPlace(
    val id: String,
    val title: String,
    val category: String,
    val coordinate: MapCoordinate,
    val source: String,
)

/**
 * Persistent controller for the consumer `maps.apple.com` renderer.
 *
 * The WebView is hosted directly by Compose's AndroidView interop. This keeps Apple tile/WebGL state mounted while
 * copied sheets change and gives the WebView the platform touch stream without a sibling-event relay. The injected
 * adapter retains Apple's selected annotation, creates app-origin selections
 * with MapKit's native marker, keeps scroll/zoom/rotation enabled, and forces the north compass visible. Find Nearby
 * results become bounded blue MapKit markers without reloading the page. Tapping the native **Directions** action
 * loads Apple's unified consumer directions URL into this same WebView, so Apple's own route alternatives and camera
 * overview render beneath the native planner. This fork opens the donor Vela Activity after GO.
 * The page creates its own consumer session; this class never accepts or logs a developer token.
 * Purpose: retain the donor WebView renderer behind the fork's existing native chrome.
 * Invocation: MainActivity owns this controller; Vela guidance pauses it through Activity lifecycle.
 * Contract: host PlaceResult/RouteOption are converted to the donor's existing JSON bridge format.
 * Verification: Kotlin syntax/static checks only; WebView and navigation UI require a later authorized build.
 */
class ConsumerMapController(private val context: Context) : LocationListener {
    private val main = Handler(Looper.getMainLooper())
    private val rendererState = mutableStateOf<ConsumerRendererState>(ConsumerRendererState.Loading)
    val state: State<ConsumerRendererState> get() = rendererState
    private val cameraCenterState = mutableStateOf<MapCoordinate?>(null)
    val centerState: State<MapCoordinate?> get() = cameraCenterState
    private val locationManager = context.getSystemService(LocationManager::class.java)
    private var container: FrameLayout? = null
    private var webView: WebView? = null
    private var ready = false
    @Volatile private var disposed = false
    @Volatile private var resumed = false
    private var locationEnabled = false
    private var mapType = "standard"
    private var currentCenter = MapCoordinate(37.7749, -122.4194)
    private var selectedCallback: (ConsumerSelectedPlace) -> Unit = {}
    private var longPressCallback: (MapCoordinate) -> Unit = {}
    private var gestureCallback: () -> Unit = {}
    private var desiredPin: JSONObject? = null
    private var desiredBrowsePlaces: JSONArray? = null
    private var desiredFavouritePlaces = JSONArray()
    private var desiredRoutes: JSONObject? = null
    private var desiredProgress = 0f
    private var desiredNav: JSONObject? = null
    private var desiredManeuver: JSONObject? = null
    private var desiredUserLocation: MapCoordinate? = null
    private var desiredCamera: JSONObject? = null
    private var desiredPadding = 0
    private var pendingFit = false
    var onCameraChanged: (MapCoordinate, Double, Double) -> Unit = { _, _, _ -> }
    /** Tilt reports from the web map (degrees 0..70, patched = renderer tilt patch active). */
    var onPitchChanged: (Double, Boolean) -> Unit = { _, _ -> }
    private var desiredPitch = 0.0
    private var desiredBuildings = false
    private val flyoverStore = lazy {
        FlyoverWebTiles(context.applicationContext) { resources ->
            main.post { if (!disposed) call("setFlyoverResources", resources) }
        }
    }
    /** A network/bridge callback racing destruction must not leave a newly initialized loader alive. */
    private fun flyoverTiles(): FlyoverWebTiles = flyoverStore.value.also { if (disposed) it.close() }
    var onRouteSelected: (Int) -> Unit = {}
    private val navArrowDataUrl by lazy { drawableDataUrl(R.drawable.ic_nav_arrow) }

    fun attachTo(target: FrameLayout) {
        container = target
        if (webView == null) recreateRenderer()
    }

    fun bind(
        onSelected: (ConsumerSelectedPlace) -> Unit,
        onLongPress: (MapCoordinate) -> Unit,
        onGesture: () -> Unit,
    ) {
        selectedCallback = onSelected
        longPressCallback = onLongPress
        gestureCallback = onGesture
    }

    fun unbind() {
        selectedCallback = {}
        longPressCallback = {}
        gestureCallback = {}
    }

    fun onResume() {
        resumed = true
        if (webView == null && container != null) recreateRenderer() else webView?.onResume()
        call("setRenderingActive", "true")
        updateLocationSubscription()
    }

    fun onPause() {
        resumed = false
        call("setRenderingActive", "false")
        if (flyoverStore.isInitialized()) flyoverStore.value.pause()
        locationManager.removeUpdates(this)
        webView?.onPause()
    }

    fun destroy() {
        disposed = true
        if (flyoverStore.isInitialized()) flyoverStore.value.close()
        main.removeCallbacksAndMessages(null)
        unbind()
        onCameraChanged = { _, _, _ -> }
        onPitchChanged = { _, _ -> }
        onRouteSelected = {}
        locationManager.removeUpdates(this)
        ready = false
        webView?.let(::destroyWebView)
        webView = null
        container = null
    }

    fun reload() = recreateRenderer()

    /** Validates that a native category tray can open without navigating or rebuilding the live map page. */
    fun showHomeCategory(label: String): Boolean {
        if (!ready || label.isBlank()) {
            DiagLog.log("CONSUMERMAP", "event=home_action_unavailable", "kind=category")
            return false
        }
        DiagLog.log("CONSUMERMAP", "event=home_action", "kind=category", "mode=native-tray-stable-map")
        return true
    }

    /** Validates that a native Guide tray can open without navigating or rebuilding the live map page. */
    fun showGuide(curatedId: String): Boolean {
        if (!ready || !curatedId.matches(Regex("[0-9]{1,20}"))) {
            DiagLog.log("CONSUMERMAP", "event=home_action_unavailable", "kind=guide")
            return false
        }
        DiagLog.log("CONSUMERMAP", "event=home_action", "kind=guide", "mode=native-tray-stable-map")
        return true
    }

    /** Purpose/Visual: blue MapKit result markers for the existing native result rows.
     * Invocation: MainActivity search callback. Contract: preserve host IDs; at most 101 markers (an airport list: 100 places and the airport).
     * Verification: source payload and parser checks; marker clicks remain device-unverified. */
    fun setBrowsePlaces(places: List<PlaceResult>) {
        desiredBrowsePlaces = JSONArray().apply {
            places.take(101).forEach { result ->
                val place = result
                if (place.lat in -85.05112878..85.05112878 && place.lon in -180.0..180.0) {
                    put(JSONObject()
                        .put("id", result.id.take(180))
                        .put("title", place.name.take(160))
                        .put("category", place.type.orEmpty().take(120))
                        .put("latitude", place.lat)
                        .put("longitude", place.lon))
                }
            }
        }
        call("setBrowsePlaces", desiredBrowsePlaces.toString())
        DiagLog.log("CONSUMERMAP", "event=browse_markers", "count=${desiredBrowsePlaces?.length() ?: 0}")
    }

    fun clearBrowsePlaces() {
        desiredBrowsePlaces = null
        call("setBrowsePlaces", "[]")
    }

    /** Purpose/Visual: persistent gold star markers for every saved favourite.
     * Invocation: host observes FavouritePlaces; readiness replays the latest snapshot.
     * Contract: separate annotation ownership from search and selected pins; no camera changes or result cap.
     * Verification: Kotlin/JavaScript syntax and source review; actual marker interaction pending. */
    fun setFavouritePlaces(places: List<PlaceResult>) {
        desiredFavouritePlaces = JSONArray().apply {
            places.forEach { place ->
                if (place.lat in -90.0..90.0 && place.lon in -180.0..180.0) {
                    put(JSONObject().put("id", place.id).put("title", place.name)
                        .put("category", place.type.orEmpty())
                        .put("latitude", place.lat).put("longitude", place.lon))
                }
            }
        }
        call("setFavouritePlaces", desiredFavouritePlaces.toString())
        call("setBrowsePlaces", desiredBrowsePlaces?.toString() ?: "[]")
    }

    /** Opens Apple's consumer route page so its normal route labels and overview camera own Directions preview. */
    fun showConsumerDirections(
        origin: MapCoordinate,
        destination: MapCoordinate,
        mode: String,
        waypoints: List<MapCoordinate>,
        avoidTolls: Boolean,
        avoidHighways: Boolean,
    ): Boolean {
        if (!origin.isConsumerCoordinate() || !destination.isConsumerCoordinate() || waypoints.any { !it.isConsumerCoordinate() }) {
            return false
        }
        desiredRoutes = null
        desiredProgress = 0f
        val url = Uri.Builder().scheme("https").authority("maps.apple.com").appendPath("directions")
            .appendQueryParameter("source", origin.consumerQueryValue())
            .appendQueryParameter("destination", destination.consumerQueryValue())
            .appendQueryParameter("mode", when (mode) {
                "Walk" -> "walking"
                "Cycle" -> "cycling"
                "Transit" -> "transit"
                else -> "driving"
            })
            .apply {
                waypoints.forEach { appendQueryParameter("waypoint", it.consumerQueryValue()) }
                buildList {
                    if (avoidTolls) add("tolls")
                    if (avoidHighways) add("highways")
                }.takeIf { it.isNotEmpty() }?.let { appendQueryParameter("avoid", it.joinToString(",")) }
            }
            .build().toString()
        main.post { webView?.loadUrl(url) }
        DiagLog.log("CONSUMERMAP", "event=consumer_directions", "mode=${mode.take(16)}", "stops=${waypoints.size}")
        return true
    }

    /** Purpose: restore Apple's place framing. Invocation: host exit from consumer Directions.
     * Contract: only name and valid coordinates enter an HTTPS URL. Verification: static/source only. */
    fun showConsumerPlace(place: PlaceResult) {
        if (place.lat !in -85.05112878..85.05112878 || place.lon !in -180.0..180.0) return
        val url = Uri.Builder().scheme("https").authority("maps.apple.com").appendPath("place")
            .appendQueryParameter("coordinate", "${place.lat},${place.lon}")
            .appendQueryParameter("name", place.name.take(160))
            .build().toString()
        main.post { webView?.loadUrl(url) }
    }

    fun center(): MapCoordinate = currentCenter

    fun lastKnownLocation(): MapCoordinate? {
        if (!hasLocationPermission()) return null
        return runCatching {
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .mapNotNull(locationManager::getLastKnownLocation)
                .maxByOrNull(Location::getTime)
                ?.let { MapCoordinate(it.latitude, it.longitude) }
        }.getOrNull()
    }

    fun setMapType(value: String) {
        mapType = when (value.lowercase()) {
            "satellite" -> "satellite"
            "hybrid" -> "hybrid"
            else -> "standard"
        }
        call("setMapType", JSONObject.quote(mapType))
        DiagLog.log("CONSUMERMAP", "event=map_type", "value=$mapType")
    }

    fun setTrafficEnabled(enabled: Boolean) {
        DiagLog.log("CONSUMERMAP", "event=traffic_request", "enabled=${if (enabled) 1 else 0}", "supported=0")
    }

    /** 2D/3D tilt of the Apple web map in degrees (0 = flat, max 70) over [animMs]. Needs TiltRendererPatch; JS answers via onPitch. */
    fun setPitch(degrees: Double, animMs: Int = 0) {
        desiredPitch = degrees.coerceIn(0.0, 70.0)
        call("setPitch", "$desiredPitch,${animMs.coerceAtLeast(0)}")
        DiagLog.log("CONSUMERMAP", "event=pitch_request", "deg=$desiredPitch", "ms=$animMs", "ready=${if (ready) 1 else 0}")
    }

    /** Purpose: control our decoded building meshes, default off.
     * Invocation: MainActivity's 2D/3D button; readiness replays the latest intent, including off.
     * Contract: separate from camera pitch; JavaScript gates only our custom draw/fetch pass.
     * Verification: Kotlin/JavaScript syntax and source checks; device behavior pending. */
    fun setBuildings3DEnabled(enabled: Boolean) {
        desiredBuildings = enabled
        call("setBuildings3DEnabled", enabled.toString())
    }

    /** Purpose: synchronize card selection without replacing Apple's category annotation.
     * Invocation: MainActivity place selection/clear; readiness replays the same identity.
     * Contract: placeId distinguishes POIs from dropped coordinates, even after detail coordinates change.
     * Visual: retain category glyph/color; only dropped coordinates use red. Verification: source checks; UI pending. */
    fun setPin(
        coordinate: MapCoordinate?,
        showBalloon: Boolean,
        tint: Color,
        @Suppress("UNUSED_PARAMETER") face: ImageBitmap?,
        label: String,
        placeId: String? = null,
    ) {
        desiredPin = coordinate?.let {
            JSONObject()
                .put("id", placeId ?: "app-pin:${it.latitude},${it.longitude}")
                .put("isPlace", placeId != null)
                .put("title", label.take(160))
                .put("category", if (face == null) "Marked Location" else "Selected place")
                .put("latitude", it.latitude)
                .put("longitude", it.longitude)
                .put("color", String.format("#%06X", 0xFFFFFF and tint.toArgb()))
                .put("expanded", showBalloon)
        }
        call("setPin", desiredPin?.toString() ?: "null")
    }

    /**
     * Purpose: draws Apple-style route alternatives, traffic segments, route reveal, and ghost reroute state.
     * Invocation: Directions preview, GO, overview toggle, and reroute redraws call this with host Route models.
     * Contract: previous primary geometry is copied into a gray ghost payload before replacement; clearRoutes()
     * remains the explicit teardown path. Verification: source/static only in this turn; WebView UI unverified.
     */
    fun drawRoutes(
        routes: List<RouteOption>,
        labels: List<Pair<String, String>>?,
        fitAndReveal: Boolean,
    ) {
        val ghostRoute = desiredRoutes
            ?.optJSONArray("routes")
            ?.optJSONObject(0)
            ?.optJSONArray("points")
        desiredRoutes = JSONObject()
            .put("reveal", fitAndReveal)
            .put("ghost", ghostRoute)
            .put("routes", JSONArray().apply {
                routes.forEachIndexed { routeIndex, route ->
                    put(JSONObject()
                        .put("points", JSONArray().apply {
                            route.points.forEach { put(JSONArray().put(it.first).put(it.second)) }
                        })
                        .put("traffic", JSONArray()) // Host preview has geometry but no segment traffic data.
                        .put("time", labels?.getOrNull(routeIndex)?.first ?: "")
                        .put("subtitle", labels?.getOrNull(routeIndex)?.second ?: ""))
                }
            })
        desiredProgress = 0f
        call("setRoutes", desiredRoutes.toString())
        DiagLog.log("CONSUMERMAP", "event=routes", "count=${routes.size}", "reveal=${if (fitAndReveal) 1 else 0}", "camera=consumer")
    }

    fun clearRoutes() {
        desiredRoutes = null
        desiredProgress = 0f
        call("clearRoutes")
        DiagLog.log("CONSUMERMAP", "event=routes_clear")
    }

    fun setRouteProgress(progress: Float) {
        desiredProgress = progress.coerceIn(0f, 1f)
        call("setRouteProgress", desiredProgress.toString())
    }

    fun centerOn(
        coordinate: MapCoordinate,
        zoom: Double? = null,
        rotation: Double? = null,
        bottomPaddingPx: Int = 0,
        animated: Boolean = true,
        exact: Boolean = false, // reach [zoom] for certain: centre and zoom as one move (needs zoom)
    ) {
        val payload = JSONObject()
            .put("latitude", coordinate.latitude)
            .put("longitude", coordinate.longitude)
            .put("distance", zoom?.let { zoomToCameraDistance(it, coordinate.latitude) })
            .put("rotation", rotation)
            .put("bottomPadding", bottomPaddingPx.coerceAtLeast(0))
            .put("animated", animated)
            .put("exact", exact && zoom != null)
        desiredCamera = payload
        call("setCamera", payload.toString())
        DiagLog.log("CONSUMERMAP", "event=camera", "zoom=${zoom ?: -1.0}", "rotation=${rotation ?: -1.0}")
    }

    /**
     * Purpose: one-tap navigation overview camera for the active route.
     * Invocation: NavOverlay overview button asks AppleMapsScreen to frame the whole selected route.
     * Contract: computes a conservative WebMercator-style zoom from the host polyline; it does not mutate route
     * overlays or navigation state. Verification: source/static only in this turn; WebView camera UI unverified.
     */
    fun centerOnRoute(points: List<MapCoordinate>) {
        val valid = points.filter { it.isConsumerCoordinate() }
        if (valid.size < 2) return
        val south = valid.minOf { it.latitude }
        val north = valid.maxOf { it.latitude }
        val west = valid.minOf { it.longitude }
        val east = valid.maxOf { it.longitude }
        val latitude = (south + north) / 2.0
        val longitude = (west + east) / 2.0
        val latSpan = (north - south).coerceAtLeast(1e-6)
        val lonSpan = ((east - west) * cos(Math.toRadians(latitude)).coerceAtLeast(0.2)).coerceAtLeast(1e-6)
        val zoom = (log2(360.0 / maxOf(latSpan, lonSpan)) - 1.2).coerceIn(5.0, 16.0)
        centerOn(MapCoordinate(latitude, longitude), zoom = zoom, rotation = 0.0)
    }

    fun setNavigationPose(coordinate: MapCoordinate, bearing: Double, follow: Boolean, cameraDistanceMeters: Double = 320.0) {
        desiredNav = JSONObject()
            .put("latitude", coordinate.latitude)
            .put("longitude", coordinate.longitude)
            .put("bearing", bearing)
            .put("image", navArrowDataUrl)
            .put("distance", cameraDistanceMeters)
        call("setNavigationPose", desiredNav.toString())
        if (follow) centerOn(coordinate, zoom = null, rotation = bearing, bottomPaddingPx = 0, animated = false)
    }

    /**
     * Purpose: draws the on-road next-maneuver arrow over the active Apple Web route.
     * Invocation: AppleMapsScreen updates this from the active route progress and current bearing while navMode is true.
     * Contract: the arrow is a lightweight DOM marker; route progress/geometry remain owned by MapKit overlays.
     * Verification: source/static only in this turn; WebView runtime/UI remains device-unverified.
     */
    fun setNavigationManeuver(coordinate: MapCoordinate, bearing: Double) {
        desiredManeuver = JSONObject()
            .put("latitude", coordinate.latitude)
            .put("longitude", coordinate.longitude)
            .put("bearing", bearing)
            .put("image", navArrowDataUrl)
        call("setNavigationManeuver", desiredManeuver.toString())
    }

    fun clearNavigation() {
        desiredNav = null
        desiredManeuver = null
        call("clearNavigation")
    }

    fun setLocationEnabled(enabled: Boolean) {
        if (locationEnabled == enabled) return
        locationEnabled = enabled
        if (!enabled) {
            locationManager.removeUpdates(this)
            desiredUserLocation = null
            call("setUserLocation", "null")
        } else {
            lastKnownLocation()?.let(::publishLocation)
            updateLocationSubscription()
        }
    }

    override fun onLocationChanged(location: Location) = publishLocation(MapCoordinate(location.latitude, location.longitude))
    @Deprecated("Deprecated in Java") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    override fun onProviderEnabled(provider: String) = Unit
    override fun onProviderDisabled(provider: String) = Unit

    @SuppressLint("MissingPermission")
    private fun updateLocationSubscription() {
        locationManager.removeUpdates(this)
        if (!resumed || !locationEnabled || !hasLocationPermission()) return
        runCatching {
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).forEach { provider ->
                if (locationManager.isProviderEnabled(provider)) locationManager.requestLocationUpdates(provider, 1_000L, 1f, this)
            }
        }.onFailure { DiagLog.log("CONSUMERMAP", "event=location_error", "type=${it.javaClass.simpleName}") }
    }

    private fun publishLocation(coordinate: MapCoordinate) {
        desiredUserLocation = coordinate
        call("setUserLocation", JSONObject().put("latitude", coordinate.latitude).put("longitude", coordinate.longitude).toString())
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun zoomToCameraDistance(zoom: Double, latitude: Double): Double =
        (40_000_000.0 * cos(Math.toRadians(latitude)).coerceAtLeast(0.2) / 2.0.pow(zoom)).coerceAtLeast(40.0)

    private fun call(name: String, argument: String? = null) {
        if (!ready || disposed) return
        val js = if (argument == null) "window.__consumerNavAdapter&&window.__consumerNavAdapter.$name()"
            else "window.__consumerNavAdapter&&window.__consumerNavAdapter.$name($argument)"
        main.post { webView?.evaluateJavascript(js, null) }
    }

    private fun syncDesiredState() {
        setMapType(mapType)
        call("setRenderingActive", resumed.toString())
        call("setBuildings3DEnabled", desiredBuildings.toString())
        call("setBottomPadding", desiredPadding.toString())
        call("setPin", desiredPin?.toString() ?: "null")
        call("setFavouritePlaces", desiredFavouritePlaces.toString())
        call("setBrowsePlaces", desiredBrowsePlaces?.toString() ?: "[]")
        desiredRoutes?.let { call("setRoutes", it.toString()); call("setRouteProgress", desiredProgress.toString()) }
        desiredNav?.let { call("setNavigationPose", it.toString()) }
        desiredManeuver?.let { call("setNavigationManeuver", it.toString()) }
        desiredUserLocation?.let { call("setUserLocation", JSONObject().put("latitude", it.latitude).put("longitude", it.longitude).toString()) }
        desiredCamera?.let { call("setCamera", it.toString()) }
        if (desiredPitch > 0.0) call("setPitch", "$desiredPitch,0")
        if (pendingFit) { pendingFit = false; call("fitItems") }
    }

    /** Purpose: retain sheet obstruction for the next explicit camera move or result/route fit.
     * Invocation: home/directions layout. Contract: convert Android pixels to CSS pixels, but never
     * change the live camera just because search opens, closes or settles at another height.
     * Visual: closing search leaves the map in place. Verification: source/syntax; device pending. */
    fun setBottomPadding(pixels: Int) {
        desiredPadding = (pixels / context.resources.displayMetrics.density).roundToInt().coerceAtLeast(0)
        call("setBottomPadding", desiredPadding.toString())
    }

    /** Purpose: use MapKit's own fit operation for visible results/route geometry.
     * Invocation: completed search or route preview. Contract: valid existing annotations/overlays only.
     * Verification: Apple showItems documentation and JS syntax; rendered framing pending. */
    fun fitItems() { if (ready) call("fitItems") else pendingFit = true }

    /** Purpose: supply the existing glass blur with the settled WebView drawing.
     * Invocation: host camera callback. Contract: main thread, measured view only, caller owns bitmap.
     * Verification: source-only; WebGL capture quality must be checked on the device. */
    fun snapshot(): Bitmap? {
        val view = webView ?: return null
        if (view.width <= 0 || view.height <= 0 || disposed) return null
        return Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun recreateRenderer() {
        main.post {
            if (disposed) return@post
            if (flyoverStore.isInitialized()) flyoverStore.value.pause()
            ready = false
            rendererState.value = ConsumerRendererState.Loading
            webView?.let(::destroyWebView)
            val target = container ?: return@post
            val view = WebView(context).apply {
                WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
                setBackgroundColor(android.graphics.Color.rgb(246, 243, 234))
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.cacheMode = WebSettings.LOAD_DEFAULT
                settings.setSupportZoom(false)
                settings.builtInZoomControls = false
                settings.displayZoomControls = false
                settings.setGeolocationEnabled(false)
                settings.setSupportMultipleWindows(false)
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                addJavascriptInterface(Bridge(), "AndroidConsumerNav")
                webViewClient = client
                webChromeClient = chrome
                AppleWebSession.attach(this)   // native search reuses this page's cookies and User-Agent
                loadUrl(CONSUMER_URL)
            }
            webView = view
            target.addView(view, 0, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            if (resumed) view.onResume()
            DiagLog.log("CONSUMERMAP", "event=load", "sdk=${Build.VERSION.SDK_INT}")
        }
    }

    private fun destroyWebView(view: WebView) {
        (view.parent as? FrameLayout)?.removeView(view)
        view.removeJavascriptInterface("AndroidConsumerNav")
        view.stopLoading()
        view.webChromeClient = null
        view.webViewClient = WebViewClient()
        view.destroy()
    }

    private val client = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame) return false
            return !request.url.isAllowedConsumerPage()
        }

        // Purpose/Invocation: patch bootstrap imagery limits and tilt resources on WebView network threads.
        // Contract: bootstrap data is not cached; all tile requests keep Apple's original source and credentials.
        // Verification/Visual: live satellite/hybrid pinch and imagery checked; native delivery compiled on GitHub.
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            when {
                request.method == "GET" && SatelliteZoomConfiguration.matches(request.url) ->
                    SatelliteZoomConfiguration.response(request.url.toString(), request.requestHeaders)
                TiltRendererPatch.isRenderer(request.url) -> TiltRendererPatch.response(request.url.toString(), request.requestHeaders)
                request.url.host == "maps.apple.com" && request.url.path?.startsWith("/__iosmaps/bldg/") == true -> buildingTileResponse(request.url)
                request.url.host == "maps.apple.com" && request.url.path?.startsWith("/__iosmaps/tree") == true -> treeResponse(request.url)
                request.url.host == "maps.apple.com" && request.url.path?.startsWith("/__iosmaps/flyover/") == true -> flyoverTiles().response(request.url)
                else -> null
            }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            ready = false
            rendererState.value = ConsumerRendererState.Loading
            DiagLog.log("CONSUMERMAP", "event=page_started")
        }

        override fun onPageFinished(view: WebView, url: String?) {
            // Purpose/Invocation: connect native map controls after the consumer page finishes loading.
            // Contract: terminate the Flyover IIFE before the adapter IIFE; a newline alone chains calls.
            // Visual: adapter readiness clears Loading Apple Maps and hides duplicate website controls.
            // Verification: exercise the joined scripts on live Maps, including repeated injection and tilt.
            if (url?.let(Uri::parse)?.isAllowedConsumerPage() == true) view.evaluateJavascript(FLYOVER_WEB_SCRIPT + "\n;\n" + TREE_WEB_SCRIPT + "\n;\n" + CONSUMER_NAV_SCRIPT, null)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) rendererState.value = ConsumerRendererState.Error("maps.apple.com", error.description.toString().take(160))
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            if (request.isForMainFrame) rendererState.value = ConsumerRendererState.Error("maps.apple.com", "HTTP ${errorResponse.statusCode}")
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            DiagLog.log("CONSUMERMAP", "event=renderer_gone", "crashed=${if (detail.didCrash()) 1 else 0}")
            if (webView === view) webView = null
            (view.parent as? FrameLayout)?.removeView(view)
            view.destroy()
            rendererState.value = ConsumerRendererState.Error("Map renderer stopped", "Reload the Apple map renderer")
            return true
        }
    }

    private val chrome = object : WebChromeClient() {
        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            if (message.messageLevel() != ConsoleMessage.MessageLevel.LOG) {
                DiagLog.log(
                    "CONSUMERMAP",
                    "event=console",
                    "level=${message.messageLevel()}",
                    "line=${message.lineNumber()}",
                    "source=${message.sourceId().takeLast(80)}",
                    "message=${message.message().take(180)}",
                )
            }
            return true
        }
    }

    private inner class Bridge {
        /** Purpose: deliver camera demand to the existing native Flyover source without UI-thread decoding.
         * Invocation: JS visible/ancestor/preload plan; release diagnostics remain disabled.
         * Contract: WebView bridge thread publishes only keys; requests and HEIC preparation stay on network threads.
         * Verification: source/parser checks; GitHub build and real WebView acceptance pending. */
        @JavascriptInterface fun onFlyoverPlan(raw: String) {
            if (!disposed && resumed) flyoverTiles().updatePlan(raw)
        }
        /** Purpose/Invocation: forward a settled renderer's idle demand to the existing disk-preparation worker.
         * Contract: only while resumed; bounded keys are validated by the source, no UI-thread I/O.
         * Verification: source lifecycle/real tile cache checks and GitHub compilation. */
        @JavascriptInterface fun onFlyoverIdle(raw: String) {
            if (!disposed && resumed) flyoverTiles().prepareIdle(raw)
        }
        @JavascriptInterface fun diagnosticsEnabled(): Boolean = BuildConfig.DEBUG
        /** Clear only our geometry error after tile readiness or switching3D off; preserve base-renderer errors. */
        @JavascriptInterface fun onGeometryReady() = main.post {
            val error = rendererState.value as? ConsumerRendererState.Error
            if (!disposed && ready && error?.title in setOf("3D imagery unavailable", "3D rendering unavailable")) rendererState.value = ConsumerRendererState.Ready
        }
        // Purpose: readiness is idempotent for a live document. Repeated page-finished callbacks must
        // not replay an old camera target after a user pan/search close. A real load resets ready.
        // Verification: existing repeated-ready device logs and source checks; updated UI pending.
        @JavascriptInterface fun onReady() = main.post {
            if (disposed || ready) return@post
            ready = true
            rendererState.value = ConsumerRendererState.Ready
            syncDesiredState()
            DiagLog.log("CONSUMERMAP", "event=ready")
        }

        @JavascriptInterface fun onSelected(raw: String) = main.post {
            if (disposed) return@post
            val p = runCatching { JSONObject(raw.take(2_048)) }.getOrNull() ?: return@post
            val lat = p.optDouble("latitude", Double.NaN)
            val lon = p.optDouble("longitude", Double.NaN)
            if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return@post
            selectedCallback(ConsumerSelectedPlace(
                id = p.optString("id").take(180),
                title = p.optString("title", "Marked Location").take(160),
                category = p.optString("category", "Apple place").take(120),
                coordinate = MapCoordinate(lat, lon),
                source = p.optString("source", "apple-place").take(40),
            ))
            DiagLog.log("CONSUMERMAP", "event=selection", "source=${p.optString("source", "unknown").take(40)}")
        }

        @JavascriptInterface fun onLongPress(raw: String) = main.post {
            val p = runCatching { JSONObject(raw.take(256)) }.getOrNull() ?: return@post
            val lat = p.optDouble("latitude", Double.NaN)
            val lon = p.optDouble("longitude", Double.NaN)
            if (lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0) {
                longPressCallback(MapCoordinate(lat, lon))
                DiagLog.log("CONSUMERMAP", "event=long_press")
            }
        }

        @JavascriptInterface fun onGesture() = main.post(gestureCallback)

        @JavascriptInterface fun onBuildings(message: String) {
            DiagLog.log("CONSUMERMAP", "event=buildings", "msg=${message.take(300)}")
        }

        @JavascriptInterface fun onPitch(deg: Double, patched: Boolean) = main.post {
            if (disposed) return@post
            desiredPitch = deg.coerceIn(0.0, 70.0)
            onPitchChanged(desiredPitch, patched)
            DiagLog.log("CONSUMERMAP", "event=pitch", "deg=${"%.1f".format(deg)}", "patched=${if (patched) 1 else 0}")
        }

        @JavascriptInterface fun onCamera(raw: String) = main.post {
            if (disposed) return@post
            val p = runCatching { JSONObject(raw.take(512)) }.getOrNull() ?: return@post
            if (p.optString("event") == "controls") {
                DiagLog.log(
                    "CONSUMERMAP", "event=controls",
                    "scroll=${p.optBoolean("scroll")}", "zoom=${p.optBoolean("zoom")}",
                    "rotation=${p.optBoolean("rotation")}", "compass=${p.optString("compass").take(40)}",
                )
                return@post
            }
            val lat = p.optDouble("latitude", Double.NaN)
            val lon = p.optDouble("longitude", Double.NaN)
            if (lat.isFinite() && lon.isFinite()) {
                val center = MapCoordinate(lat, lon)
                currentCenter = center
                cameraCenterState.value = center
                onCameraChanged(center, p.optDouble("distance", 1000.0), p.optDouble("rotation", 0.0))
            }
        }

        @JavascriptInterface fun onError(title: String, detail: String) = main.post {
            rendererState.value = ConsumerRendererState.Error(title.take(80), detail.take(160))
            DiagLog.log("CONSUMERMAP", "event=adapter_error", "title=${title.take(80)}")
        }

        @JavascriptInterface fun onRoute(index: Int) = main.post {
            if (!disposed && index >= 0) onRouteSelected(index)
        }
    }

    private fun drawableDataUrl(@DrawableRes id: Int): String {
        val drawable = ContextCompat.getDrawable(context, id) ?: return ""
        val side = (48 * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, side, side)
        drawable.draw(Canvas(bitmap))
        return java.io.ByteArrayOutputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            "data:image/png;base64," + android.util.Base64.encodeToString(output.toByteArray(), android.util.Base64.NO_WRAP)
        }
    }
}

private fun Uri.isAllowedConsumerPage(): Boolean = scheme == "https" && host == "maps.apple.com"


/**
 * TiltRendererPatch — lets the Apple web map tilt (2D/3D) by patching Apple's WebGL renderer script
 * cdn.apple-mapkit.com/ti/csr/1.x.x/mk-csr.js as the WebView downloads it (user 2026-12-01).
 * Two patches, both found and box-tested on MapKit 6.1.203 (headless probe /tmp/tiltprobe/probe.py):
 *  1. camera k.gL (builds the view matrix every frame from a fresh camera clone): at the START of its body set
 *     this.vf (pitch, radians) from globalThis.__iosPitch when set. Inserting after `var m=this.view,` is a
 *     SyntaxError that silently kills the renderer — the anchor below cuts right after `function(){`.
 *  2. camera k.gp (unprojects a screen corner for tile coverage, module 111 tT): the original unprojects at a fixed
 *     depth, which only matches the ground top-down, so a tilted view never loaded far tiles. When pitched, gp now
 *     intersects the near→far ray with the ground plane (z = Tc[2]), clamped to the far plane. Flat view = original.
 * Fail-safe: if Apple changes the file and an anchor does not match exactly once, the ORIGINAL script is served
 * (map keeps working, 3D reports unavailable) and the result is logged to DiagLog (event=tilt_patch).
 */
/** 3D buildings: serve one decoded z15 style-73 tile to the page (AppleBuildingTiles); the JS WebGL layer draws it. Network thread. */
private fun buildingTileResponse(url: Uri): WebResourceResponse {
    val parts = url.path.orEmpty().removePrefix("/__iosmaps/bldg/").split('/')
    val headers = mapOf("Cache-Control" to "no-store", "Access-Control-Allow-Origin" to "*")
    return try {
        val z = parts.getOrNull(0)?.toIntOrNull(); val x = parts.getOrNull(1)?.toIntOrNull(); val y = parts.getOrNull(2)?.toIntOrNull()
        if (z == null || x == null || y == null) throw java.io.IOException("bad path")
        val t0 = System.nanoTime()
        val mesh = AppleBuildingTiles.mesh(z, x, y)
        DiagLog.log("CONSUMERMAP", "event=buildings_tile", "tile=$z/$x/$y", "verts=${mesh.size / 12}", "ms=${(System.nanoTime() - t0) / 1_000_000}")
        WebResourceResponse("application/octet-stream", null, 200, "OK", headers, java.io.ByteArrayInputStream(mesh))
    } catch (e: Exception) {
        DiagLog.log("CONSUMERMAP", "event=buildings_tile", "path=${url.path?.take(48)}", "error=${e.javaClass.simpleName}:${e.message?.take(100)}")
        WebResourceResponse("text/plain", "UTF-8", 503, "Unavailable", headers, java.io.ByteArrayInputStream(ByteArray(0)))
    }
}

/** 3D street trees: tree places of one tile (/__iosmaps/trees/z/x/y) or one tree model (/__iosmaps/treemodel/model/material map, hex); drawn by TreeWebRenderer. Network thread. */
private fun treeResponse(url: Uri): WebResourceResponse {
    val parts = url.path.orEmpty().removePrefix("/__iosmaps/").split('/')
    val headers = mapOf("Cache-Control" to "no-store", "Access-Control-Allow-Origin" to "*")
    return try {
        val t0 = System.nanoTime()
        val body = when {
            parts.size == 4 && parts[0] == "trees" -> AppleTreeTiles.places(parts[1].toInt(), parts[2].toInt(), parts[3].toInt())
            parts.size == 3 && parts[0] == "treemodel" -> AppleTreeTiles.model(parts[1].toULong(16).toLong(), parts[2].toULong(16).toLong())
            else -> throw java.io.IOException("bad path")
        }
        DiagLog.log("CONSUMERMAP", "event=trees", "what=${parts.joinToString("/")}", "bytes=${body.size}", "ms=${(System.nanoTime() - t0) / 1_000_000}")
        WebResourceResponse("application/octet-stream", null, 200, "OK", headers, java.io.ByteArrayInputStream(body))
    } catch (e: Exception) {
        DiagLog.log("CONSUMERMAP", "event=trees", "path=${url.path?.take(64)}", "error=${e.javaClass.simpleName}:${e.message?.take(100)}")
        WebResourceResponse("text/plain", "UTF-8", 503, "Unavailable", headers, java.io.ByteArrayInputStream(ByteArray(0)))
    }
}

private object TiltRendererPatch {
    private const val GP_OLD = "k.prototype.gp=function(m,g){m=[m,g,this.Fc[14],1];w.wa.Zc(m,m,this.gD);return[m[0]/m[3],m[1]/m[3],m[2]/m[3]]};"
    private const val GP_NEW = "k.prototype.gpOrig=function(m,g){m=[m,g,this.Fc[14],1];w.wa.Zc(m,m,this.gD);return[m[0]/m[3],m[1]/m[3],m[2]/m[3]]};" +
        "k.prototype.gp=function(m,g){if(!this.vf)return this.gpOrig(m,g);var a=[m,g,-1,1],b=[m,g,1,1];w.wa.Zc(a,a,this.gD);w.wa.Zc(b,b,this.gD);" +
        "a=[a[0]/a[3],a[1]/a[3],a[2]/a[3]];b=[b[0]/b[3],b[1]/b[3],b[2]/b[3]];var z0=this.Tc[2]||0,d=b[2]-a[2],t=d!==0?(z0-a[2])/d:1;if(!(t>=0&&t<=1))t=1;" +
        "return[a[0]+(b[0]-a[0])*t,a[1]+(b[1]-a[1])*t,z0]};"
    private const val GL_HOOK = "if(globalThis.__iosPitch!=null)this.vf=globalThis.__iosPitch;"
    private const val PITCH_NOTIFY = "this.notify(\"pitch\",m)"
    private val GL_ANCHOR = Regex("[\\w\\x24]+\\.prototype\\.[\\w\\x24]+=function\\(\\)\\{var [\\w\\x24]+=this\\.view,")
    @Volatile private var cache: Pair<String, ByteArray>? = null

    fun isRenderer(url: Uri): Boolean = url.host == "cdn.apple-mapkit.com" && url.path?.endsWith("/mk-csr.js") == true

    /** Called on the WebView's network thread. Returns null (WebView loads normally) only if the download itself fails. */
    fun response(url: String, headers: Map<String, String>?): WebResourceResponse? {
        cache?.let { if (it.first == url) return build(it.second) }
        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        return try {
            conn.connectTimeout = 10_000; conn.readTimeout = 20_000
            headers?.forEach { (k, v) -> if (!k.equals("Accept-Encoding", true)) conn.setRequestProperty(k, v) }
            if (conn.responseCode != 200) {
                DiagLog.log("CONSUMERMAP", "event=tilt_patch", "result=http_${conn.responseCode}"); return null
            }
            val src = conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
            val anchors = GL_ANCHOR.findAll(src).toList()
            val gpCount = src.split(GP_OLD).size - 1
            val out = if (anchors.size == 1 && gpCount == 1 && src.contains(PITCH_NOTIFY)) {
                val cut = anchors[0].range.first + anchors[0].value.indexOf('{') + 1
                "globalThis.__iosTiltPatch=1;" + (src.substring(0, cut) + GL_HOOK + src.substring(cut)).replace(GP_OLD, GP_NEW)
            } else src
            val patched = out !== src
            DiagLog.log("CONSUMERMAP", "event=tilt_patch", "result=${if (patched) "ok" else "skipped"}",
                "glAnchors=${anchors.size}", "gp=$gpCount", "bytes=${src.length}", "url=${url.substringAfter("mapkitVersion=", "?").take(16)}")
            val bytes = out.toByteArray(Charsets.UTF_8)
            cache = url to bytes
            build(bytes)
        } catch (e: Exception) {
            DiagLog.log("CONSUMERMAP", "event=tilt_patch", "result=error", "error=${e.javaClass.simpleName}:${e.message?.take(80)}")
            null
        } finally { conn.disconnect() }
    }

    private fun build(bytes: ByteArray) = WebResourceResponse("application/javascript", "UTF-8", 200, "OK",
        mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store"), java.io.ByteArrayInputStream(bytes))
}

private fun MapCoordinate.isConsumerCoordinate(): Boolean =
    latitude in -85.05112878..85.05112878 && longitude in -180.0..180.0

private fun MapCoordinate.consumerQueryValue(): String = "${latitude},${longitude}"

private val CONSUMER_NAV_SCRIPT = """
(() => {
  'use strict';
  const bridge = () => window.AndroidConsumerNav;
  const text = v => typeof v === 'string' ? v : '';
  if (window.__consumerNavAdapter) { window.__consumerNavAdapter.reportReady(); return; }
  const state = {map:null,pin:null,appPin:null,pinOwned:false,pinData:null,browseAnnotations:[],favouriteAnnotations:new Map(),user:null,nav:null,maneuver:null,routeOverlays:[],routePrimary:[],routeLabels:[],attempts:0,raf:false,tracking:false,trackRaf:0,pointer:null,gestureSent:false,pressing:0};
  const style = document.createElement('style');
  style.id = 'consumer-nav-style';
  style.textContent = `
    #shell-navigation,#shell-tray{display:none!important}
    #shell-map-controls{display:block!important}
    #shell-map-controls .mw-controls-container,
    #shell-map-controls #ttr-control-container,
    #shell-map-controls .mw-zoom-controls,
    #shell-map-controls .mw-legal-links,
    #shell-map-controls .mw-look-around{display:none!important}
    #shell-map-controls .mw-top-right-controls-container{pointer-events:none}
    #shell-map-controls .mw-compass{display:block!important;pointer-events:auto}
    .consumer-map-node{position:fixed;z-index:2147483000;pointer-events:auto;transform:translate(-50%,-50%)}
    #consumer-user{width:18px;height:18px;border:3px solid white;border-radius:50%;background:#0a84ff;box-shadow:0 1px 4px rgba(0,0,0,.35);pointer-events:none}
    #consumer-nav-arrow{width:48px;height:48px;pointer-events:none;transform-origin:50% 50%}
    #consumer-next-maneuver{width:34px;height:34px;pointer-events:none;transform-origin:50% 50%;filter:drop-shadow(0 1px 3px rgba(0,0,0,.35))}
    .consumer-route-label{padding:6px 10px;border-radius:8px;background:white;box-shadow:0 2px 7px rgba(0,0,0,.2);font:14px -apple-system,sans-serif;white-space:nowrap;color:#8e8e93;pointer-events:none}
    .consumer-route-label strong{display:block;color:#007aff;font-size:15px;text-align:center}
    .consumer-route-label.selected{background:#007aff;color:rgba(255,255,255,.9)}.consumer-route-label.selected strong{color:white}
    #consumer-destination{width:14px;height:14px;border:3px solid white;border-radius:50%;background:#007aff;box-sizing:border-box;pointer-events:none}
  `;
  document.head.appendChild(style);

  // Purpose/Invocation: native Look Around owns panoramas; disconnect the hidden website preview at startup.
  // Contract: its custom-element disconnect lifecycle removes map listeners and releases its renderer.
  // CSS hiding alone leaves its place-selection handler active and disables map scrolling during preview load.
  // Observe late website insertion too; document teardown owns the observer, with no polling or gesture override.
  // Visual/Verification: preserve selected POIs while touch-dragging; live Maps selection/drag/deselect exercised.
  const webLookAroundTag = 'look-around-view-element';
  function disconnectWebLookAround(root){
    if(root.nodeType!==1)return;
    if(root.matches(webLookAroundTag))root.remove();
    else root.querySelectorAll(webLookAroundTag).forEach(view=>view.remove());
  }
  const webLookAroundObserver = new MutationObserver(records=>{
    records.forEach(record=>record.addedNodes.forEach(disconnectWebLookAround));
  });
  webLookAroundObserver.observe(document.documentElement,{childList:true,subtree:true});
  disconnectWebLookAround(document.documentElement);

  function viewport(){
    const h=innerHeight+'px';
    [document.documentElement,document.body,document.querySelector('#shell-wrapper'),document.querySelector('#shell-map')].filter(Boolean).forEach(e=>{e.style.setProperty('height',h,'important');e.style.setProperty('min-height',h,'important')});
    bridge()?.onCamera(JSON.stringify({event:'viewport',height:innerHeight}));
  }
  function node(id,cls){let e=document.getElementById(id);if(!e){e=document.createElement('div');e.id=id;e.className='consumer-map-node '+(cls||'');document.body.appendChild(e)}return e}
  function point(c){return state.map?.convertCoordinateToPointOnPage(new mapkit.Coordinate(c.latitude,c.longitude))}
  function place(e,c){const p=point(c);if(!p||!Number.isFinite(p.x)||!Number.isFinite(p.y)){e.style.display='none';return}e.style.display='block';e.style.left=p.x+'px';e.style.top=p.y+'px'}
  function updateNodes(){state.raf=false;if(state.user&&state.userData)place(state.user,state.userData);if(state.nav&&state.navData)place(state.nav,state.navData);if(state.maneuver&&state.maneuverData)place(state.maneuver,state.maneuverData);state.routeLabels.forEach(x=>place(x.node,x.coordinate));if(state.destination)place(state.destination,state.destinationData)}
  function queue(){if(!state.raf){state.raf=true;requestAnimationFrame(updateNodes)}}
  function trackNodes(){if(!state.tracking)return;updateNodes();state.trackRaf=requestAnimationFrame(trackNodes)}
  function startTracking(){if(state.tracking)return;state.tracking=true;state.trackRaf=requestAnimationFrame(trackNodes)}
  function stopTracking(){state.tracking=false;if(state.trackRaf)cancelAnimationFrame(state.trackRaf);state.trackRaf=0;queue()}
  function publishCamera(){const c=state.map?.center;if(c)bridge()?.onCamera(JSON.stringify({latitude:c.latitude,longitude:c.longitude,distance:state.map.cameraDistance,rotation:state.map.rotation}))}
  function urlPlaceId(){try{return new URL(location.href).searchParams.get('place-id')||''}catch(_){return''}}
  // Purpose: preserve Apple's actual POI identity so the native card can load its rich place record.
  // Invocation: map select. Contract: annotation.id is authoritative; older MapKit can fetchPlace.
  // Never reuse an unchanged URL ID from the previous selection; reject replies after deselection.
  // Visual: selected business details/photos instead of a coordinate-only card. Verification: API/source,
  // JavaScript syntax and live Apple place response; the updated Android click path still needs a build.
  function emitSelection(a,initial,frames,source){
    const c=a?.coordinate;if(!c||state.map?.selectedAnnotation!==a)return;
    if(a.__consumerDropped){bridge()?.onSelected(JSON.stringify({id:'coordinate:'+c.latitude+','+c.longitude,title:'Marked Location',category:'Marked Location',latitude:c.latitude,longitude:c.longitude,source:'dropped-pin'}));return}
    const ownId=text(a.__consumerId)||text(a.id)||text(a.placeId);
    const now=urlPlaceId();const changedId=now&&now!==initial?now:'';
    const publish=id=>{
      if(state.map?.selectedAnnotation!==a)return;
      if(id)a.__consumerId=id;
      bridge()?.onSelected(JSON.stringify({id:id||('coordinate:'+c.latitude+','+c.longitude),title:text(a.title)||'Marked Location',category:text(a.__consumerCategory)||text(a.pointOfInterestCategory)||text(a.subtitle)||'Apple place',latitude:c.latitude,longitude:c.longitude,source:source||'apple-place'}));
    };
    if(ownId||changedId){publish(ownId||changedId);return}
    if(frames>0){requestAnimationFrame(()=>emitSelection(a,initial,frames-1,source));return}
    if(typeof a.fetchPlace==='function'){
      a.fetchPlace((error,p)=>{if(error)console.warn('Selected Apple place lookup failed');publish(text(p?.id))});
    }else publish('');
  }
  // Purpose/Invocation: a long press. Apple's page itself drops and selects a "Marked Location" pin; MapKit announces it with
  // 'long-press', the page's select event follows a few ms later. That pin IS our pin: adding one of ours deselected Apple's,
  // which closed Apple's card, shrank its pin and left three markers on one spot (reproduced 2026-12-28, longpress.py).
  // Contract: one onLongPress per press; without a pin from the page within 300 ms the native card gets the bare point.
  function droppedPin(a){
    if(!state.pressing)return false;
    clearTimeout(state.pressing);state.pressing=0;
    if(state.pinOwned)releasePin();state.pin=a;state.pinOwned=false;a.__consumerDropped=true;
    longPress(a.coordinate);return true;
  }
  function longPress(c){bridge()?.onLongPress(JSON.stringify({latitude:c.latitude,longitude:c.longitude}))}
  function watchLongPress(m){m.addEventListener('long-press',e=>{
    const c=e.pointOnPage&&m.convertPointOnPageToCoordinate(e.pointOnPage);
    clearTimeout(state.pressing);state.pressing=setTimeout(()=>{state.pressing=0;if(c)longPress(c)},300);
  })}
  function sameCoordinate(a,p){const c=a?.coordinate;return !!c&&Math.abs(c.latitude-p.latitude)<1e-7&&Math.abs(c.longitude-p.longitude)<1e-7}
  function releasePin(){if(state.pinOwned&&state.pin&&state.map)state.map.removeAnnotation(state.pin);if(state.map?.selectedAnnotation===state.pin)state.map.selectedAnnotation=null;state.pin=null;state.appPin=null;state.pinOwned=false;state.pinData=null}
  // Purpose/Invocation: native card echo reuses the already selected category/favourite/search annotation.
  // Contract: identity outranks detail coordinates; do not deselect/recreate a POI during enrichment.
  // Visual: preserve its icon and expansion; red is only for a dropped location. Verification: source checks; UI pending.
  function samePlace(a,p){return !!a&&!!p&&(text(a.__consumerId)||text(a.id)||text(a.placeId))===text(p.id)}
  function setPin(p){
    if(!state.map)return;
    if(!p){releasePin();return}
    if(p.isPlace){
      const current=state.map.selectedAnnotation;
      const existing=(samePlace(current,p)||(!state.pinOwned&&current===state.pin&&sameCoordinate(current,p)))?current:
        [...state.favouriteAnnotations.values(),...state.browseAnnotations].find(a=>samePlace(a,p));
      if(existing){if(existing.__consumerQuiet){existing.titleVisibility=existing.subtitleVisibility=mapkit.FeatureVisibility.Adaptive;existing.__consumerQuiet=false}if(state.pinOwned&&state.pin!==existing)releasePin();state.pin=existing;state.pinOwned=existing===state.appPin;state.pinData=p;if(state.map.selectedAnnotation!==existing)state.map.selectedAnnotation=existing;return}
    }
    const applesPin=!p.isPlace&&!state.pinOwned&&sameCoordinate(state.pin,p);   // the page's own dropped pin: keep it
    if(!applesPin&&(!samePlace(state.pin,p)||!sameCoordinate(state.pin,p))){
      if(typeof mapkit.MarkerAnnotation!=='function'){bridge()?.onError('Apple marker unavailable','Consumer map did not expose MarkerAnnotation');return}
      releasePin();state.pin=new mapkit.MarkerAnnotation(new mapkit.Coordinate(p.latitude,p.longitude),{title:p.title||'',color:p.isPlace?'#007aff':(p.color||'#ff3b30')});
      state.pin.__consumerId=p.id;state.appPin=state.pin;state.pinOwned=true;state.map.addAnnotation(state.pin);
    }
    state.pinData=p;
    if(p.expanded){if(state.map.selectedAnnotation!==state.pin)state.map.selectedAnnotation=state.pin}
    else if(state.map.selectedAnnotation===state.pin)state.map.selectedAnnotation=null;
  }
  function clearBrowsePlaces(){if(!state.map){state.browseAnnotations=[];return}state.browseAnnotations.forEach(a=>{if(state.map.selectedAnnotation===a)state.map.selectedAnnotation=null;state.map.removeAnnotation(a);if(state.pin===a)state.pin=null});state.browseAnnotations=[]}
  // A selected POI detail response is not a new search; keep its annotation alive through the card update.
  // data.isEnrouteNotice: Apple's page redraws the map with only its own annotations whenever its card changes (updateAnnotations in
  // common.js 1.8.297) and keeps others only with this mark; without it an airport list's markers vanished after a second.
  // More than 20 places: names would lie on top of each other, so only the selected marker shows its name (setPin).
  function setBrowsePlaces(items){if(Array.isArray(items)&&items.length===1&&samePlace(state.map?.selectedAnnotation,items[0]))return;clearBrowsePlaces();state.browseFavouriteIds=Array.isArray(items)?items.map(p=>text(p.id)):[];if(!state.map||!Array.isArray(items)||typeof mapkit.MarkerAnnotation!=='function')return;items.filter(p=>!state.favouriteAnnotations.has(text(p.id))).slice(0,101).forEach(p=>{if(!Number.isFinite(p.latitude)||!Number.isFinite(p.longitude))return;const a=new mapkit.MarkerAnnotation(new mapkit.Coordinate(p.latitude,p.longitude),{title:text(p.title),subtitle:text(p.category),color:'#007aff',glyphText:'•',data:{isEnrouteNotice:true}});if(items.length>21){a.titleVisibility=a.subtitleVisibility=mapkit.FeatureVisibility.Hidden;a.__consumerQuiet=true}a.__consumerId=text(p.id);a.__consumerCategory=text(p.category);state.browseAnnotations.push(a);state.map.addAnnotation(a)})}
  // Favourites own their annotations independently; removing search or a selected pin cannot delete a star.
  function setFavouritePlaces(items){
    if(!state.map||!Array.isArray(items))return;
    if(typeof mapkit.MarkerAnnotation!=='function'){bridge()?.onError('Favourite markers unavailable','Consumer map did not expose MarkerAnnotation');return}
    const wanted=new Map(items.map(p=>[text(p.id),p]));
    state.favouriteAnnotations.forEach((a,id)=>{if(!wanted.has(id)){state.map.removeAnnotation(a);if(state.pin===a){state.pin=null;state.pinOwned=false}state.favouriteAnnotations.delete(id)}});
    wanted.forEach((p,id)=>{
      if(!Number.isFinite(p.latitude)||!Number.isFinite(p.longitude))return;
      let a=state.favouriteAnnotations.get(id);
      if(!a){a=new mapkit.MarkerAnnotation(new mapkit.Coordinate(p.latitude,p.longitude),{title:text(p.title),subtitle:text(p.category),color:'#ffcc00',glyphColor:'#664d00',glyphText:'★'});a.__consumerId=id;a.__consumerCategory=text(p.category);state.favouriteAnnotations.set(id,a);state.map.addAnnotation(a)}
      if(state.pinOwned&&sameCoordinate(state.pin,p)){releasePin();state.pin=a}
    });
  }
  function setUserLocation(p){state.userData=p;if(!p){state.user?.remove();state.user=null;return}state.user=node('consumer-user');queue()}
  function setNavigationPose(p){state.navData=p;state.nav=node('consumer-nav-arrow');state.nav.innerHTML='<img alt="" width="48" height="48" src="'+(p.image||'')+'">';state.nav.style.transform='translate(-50%,-50%) rotate('+p.bearing+'deg)';if(state.map&&Number.isFinite(p.distance))state.map.setCameraDistanceAnimated(p.distance,false);queue()}
  function setNavigationManeuver(p){state.maneuverData=p;state.maneuver=node('consumer-next-maneuver');state.maneuver.innerHTML='<img alt="" width="34" height="34" src="'+(p.image||'')+'">';state.maneuver.style.transform='translate(-50%,-50%) rotate('+p.bearing+'deg)';queue()}
  function clearNavigation(){state.navData=null;state.nav?.remove();state.nav=null;state.maneuverData=null;state.maneuver?.remove();state.maneuver=null}
  function clearRoutes(){if(state.map&&state.routeOverlays.length)state.map.removeOverlays(state.routeOverlays);state.routeOverlays=[];state.routePrimary=[];state.routeLabels.forEach(x=>x.node.remove());state.routeLabels=[];state.destination?.remove();state.destination=null}
  function coords(raw){return raw.map(p=>new mapkit.Coordinate(p[0],p[1]))}
  function line(points,options,primary){const o=new mapkit.PolylineOverlay(points,{style:new mapkit.Style(options)});state.map.addOverlay(o);state.routeOverlays.push(o);if(primary)state.routePrimary.push(o);return o}
  function trafficColor(level){return level==='slow'?'#ff9f0a':level==='heavy'?'#ff3b30':level==='severe'?'#a80000':'#007aff'}
  function setRoutes(payload){const ghost=payload?.ghost?coords(payload.ghost):null;clearRoutes();if(!state.map||!payload?.routes?.length)return;if(ghost&&ghost.length>1)line(ghost,{strokeColor:'#8e8e93',strokeOpacity:.46,lineWidth:5,lineCap:'round',lineJoin:'round'},false);payload.routes.forEach((r,i)=>{const firstOverlay=state.routeOverlays.length;const c=coords(r.points);if(c.length<2)return;if(i>0){line(c,{strokeColor:'#8e8e93',strokeOpacity:.62,lineWidth:4.5,lineCap:'round',lineJoin:'round'},false)}else{line(c,{strokeColor:'#ffffff',lineWidth:10,lineCap:'round',lineJoin:'round',strokeEnd:payload.reveal?0:1},true);if(r.traffic?.length){r.traffic.forEach(t=>{const seg=c.slice(Math.max(0,t.start),Math.min(c.length,t.end+1));if(seg.length>1)line(seg,{strokeColor:trafficColor(t.level),lineWidth:6,lineCap:'round',lineJoin:'round',strokeEnd:payload.reveal?0:1},true)})}else line(c,{strokeColor:'#007aff',lineWidth:6,lineCap:'round',lineJoin:'round',strokeEnd:payload.reveal?0:1},true)}state.routeOverlays.slice(firstOverlay).forEach(o=>{o.__consumerRouteIndex=i;o.enabled=true});if(r.time){const n=document.createElement('div');n.className='consumer-map-node consumer-route-label '+(i===0?'selected':'');n.innerHTML='<strong></strong><span></span>';n.querySelector('strong').textContent=r.time;n.querySelector('span').textContent=r.subtitle||'';n.style.pointerEvents='auto';n.onclick=()=>bridge()?.onRoute(i);document.body.appendChild(n);state.routeLabels.push({node:n,coordinate:r.points[Math.floor(r.points.length/2)]&&{latitude:r.points[Math.floor(r.points.length/2)][0],longitude:r.points[Math.floor(r.points.length/2)][1]}})}});const last=payload.routes[0].points[payload.routes[0].points.length-1];if(last){state.destination=node('consumer-destination');state.destinationData={latitude:last[0],longitude:last[1]}}queue();if(payload.reveal){const start=performance.now();const tick=now=>{const p=Math.max(0,Math.min(1,(now-start)/1400));state.routePrimary.forEach(o=>o.style.strokeEnd=p);if(p<1)requestAnimationFrame(tick)};requestAnimationFrame(tick)}}
  function setRouteProgress(t){const v=Math.max(0,Math.min(1,Number(t)||0));state.routePrimary.forEach(o=>o.style.strokeStart=v)}
  // Tilt (2D/3D): mk-csr.js is patched natively by TiltRendererPatch (gL pitch override + ground-intersect tile coverage).
  // globalThis.__iosTiltPatch is set only when that patch applied; POSITIVE renderer pitch = horizon at the top (user phone screenshot 2026-12-01; negative was upside down).
  state.pitch = 0; state.buildingsEnabled = false; state.renderingActive = true; let tiltAnim = 0, nudgeFlip = false, nudgeFrame = 0;
  // Purpose: coalesce camera/tile invalidations into one pending repaint using the latest camera.
  // Contract: on-demand only; uploads request another frame while work remains, pause cancels it.
  // Verification: JS syntax and actual scheduler checks; device frame timing pending.
  function nudge(){if(nudgeFrame||!state.map||!state.renderingActive)return;nudgeFrame=requestAnimationFrame(()=>{
    nudgeFrame=0;const m=state.map;if(!m||!state.renderingActive)return;const d=m.cameraDistance;
    nudgeFlip=!nudgeFlip;m.setCameraDistanceAnimated(d*(nudgeFlip?1.00001:0.99999),false);
  })}
  function applyPitch(deg){state.pitch=Math.max(0,Math.min(70,deg));globalThis.__iosPitch=state.pitch>0.01?state.pitch*Math.PI/180:null;nudge()}
  function reportPitch(){bridge()?.onPitch(state.pitch,!!globalThis.__iosTiltPatch)}
  function setPitch(deg,ms){if(!globalThis.__iosTiltPatch){reportPitch();return}cancelAnimationFrame(tiltAnim);const from=state.pitch,to=Math.max(0,Math.min(70,Number(deg)||0)),dur=Math.max(0,Number(ms)||0),t0=performance.now();if(!dur){applyPitch(to);reportPitch();return}const step=now=>{const k=Math.min(1,(now-t0)/dur),e=1-Math.pow(1-k,3);applyPitch(from+(to-from)*e);if(k<1)tiltAnim=requestAnimationFrame(step);else reportPitch()};tiltAnim=requestAnimationFrame(step)}
  // Two-finger vertical drag tilts (iOS gesture). Starts only when both fingers move the same way with little spread change,
  // then the touch/pointer moves are kept from MapKit so it does not also pinch-zoom.
  const tg={armed:false,on:false,ay:0,by:0,sep:0,p0:0};
  const two=e=>e.touches&&e.touches.length===2;
  addEventListener('touchstart',e=>{if(!two(e)){tg.armed=false;return}const a=e.touches[0],b=e.touches[1];tg.armed=true;tg.on=false;tg.ay=a.clientY;tg.by=b.clientY;tg.sep=Math.hypot(a.clientX-b.clientX,a.clientY-b.clientY);tg.p0=state.pitch},{capture:true,passive:false});
  addEventListener('touchmove',e=>{if(!tg.armed||!two(e)||!globalThis.__iosTiltPatch)return;const a=e.touches[0],b=e.touches[1],da=a.clientY-tg.ay,db=b.clientY-tg.by,sep=Math.hypot(a.clientX-b.clientX,a.clientY-b.clientY);if(!tg.on){if(Math.abs(sep-tg.sep)>24){tg.armed=false;return}if(Math.abs(da)<10||Math.abs(db)<10||da*db<=0)return;tg.on=true;tg.ay=a.clientY;tg.by=b.clientY;tg.p0=state.pitch}e.preventDefault();e.stopImmediatePropagation();cancelAnimationFrame(tiltAnim);applyPitch(tg.p0-((a.clientY-tg.ay)+(b.clientY-tg.by))/2*0.3)},{capture:true,passive:false});
  addEventListener('touchend',e=>{if(tg.on){e.stopImmediatePropagation();reportPitch()}if(!two(e)){tg.armed=false;tg.on=false}},{capture:true,passive:false});
  addEventListener('pointermove',e=>{if(tg.on&&e.pointerType==='touch'){e.preventDefault();e.stopImmediatePropagation()}},{capture:true,passive:false});
  // 3D buildings (Claude 2026-12-01): Apple style-73 building meshes (AppleBuildingTiles, served at /__iosmaps/bldg/15/x/y)
  // drawn INSIDE Apple's renderer through MapKit's own WebGLLayer, above its Buildings layer. The view matrix is rebuilt from
  // the layer camera (bounds = unpitched, unrotated canvas rect; origin = left/bottom corner, y from north; measured 2026-12-01): P(fovy,aspect,.15d,max(2.3d,..)) * T(0,0,-d) * RX(-pitch) *
  // RZ(rotation), d = height/2/tan(fovy/2) — checked equal to the renderer's own matrix flat and tilted+rotated (headless).
  // Tiles are positioned relative to the map centre (float precision). GPU uploads happen only inside render(), and the
  // renderer's VAO/buffer bindings are restored afterwards. Vertex = 12 B: int16 x,y (tile units*16384, y up), uint16 height dm,
  // u8 face, u8 0, u8 r,g,b, u8 0. Logs go to Android via bridge onBuildings (DiagLog event=buildings).
  const BZ = 15, BN = 1 << BZ;
  const BL = {gl:null, prog:null, loc:null, tiles:new Map(), order:[], queue:[], pending:new Map(), failed:new Map(), layer:null, drawn:-1, loaded:0, err:0, upload:null, bytes:0, readyBytes:0, wanted:new Set(), mode:null};
  const FL = new IosFlyoverRenderer({requestFrame:nudge,plan:keys=>bridge()?.onFlyoverPlan(JSON.stringify(keys)),
    idle:keys=>bridge()?.onFlyoverIdle(JSON.stringify(keys)),
    qualityEnabled:()=>true,
    debug:!!bridge()?.diagnosticsEnabled(),report:message=>bReport('flyover '+message),
    error:message=>{if(FL.lastError!==message){FL.lastError=message;bReport(message);if(!FL.drawList().length)bridge()?.onError('3D imagery unavailable','Check your connection or reload the map.')}},
    recovered:()=>{if(FL.lastError){FL.lastError='';bridge()?.onGeometryReady()}}});
  function bReport(msg){if(!FL.env.debug)return;try{bridge()?.onBuildings(String(msg).slice(0,300))}catch(e){}}
  // Apple's 3D street trees (TreeWebRenderer.kt), drawn right after the 3D buildings in the same standard-map 3D pass.
  const TR = new IosTreeRenderer({requestFrame:nudge,report:bReport});
  function bMul(a,b){const o=new Array(16);for(let i=0;i<4;i++)for(let j=0;j<4;j++){let s=0;for(let k=0;k<4;k++)s+=a[k*4+j]*b[i*4+k];o[i*4+j]=s}return o}
  function bT(x,y,z){return [1,0,0,0, 0,1,0,0, 0,0,1,0, x,y,z,1]}
  function bRX(a){const c=Math.cos(a),s=Math.sin(a);return [1,0,0,0, 0,c,s,0, 0,-s,c,0, 0,0,0,1]}
  function bRZ(a){const c=Math.cos(a),s=Math.sin(a);return [c,s,0,0, -s,c,0,0, 0,0,1,0, 0,0,0,1]}
  function bPersp(f,asp,n,fa){const e=1/Math.tan(f/2),q=1/(n-fa);return [e/asp,0,0,0, 0,e,0,0, 0,0,(fa+n)*q,-1, 0,0,2*fa*n*q,0]}
  function bShader(gl,type,src){const s=gl.createShader(type);gl.shaderSource(s,src);gl.compileShader(s);if(!gl.getShaderParameter(s,gl.COMPILE_STATUS))throw new Error(gl.getShaderInfoLog(s));return s}
  function bAdded(gl){
    BL.gl=gl;
    const vs='#version 300 es\nin vec2 aPos;in float aH;in vec3 aCol;uniform mat4 uVP;uniform vec2 uOff;uniform float uTile;uniform float uZ;out vec3 vCol;\nvoid main(){vec2 p=uOff+aPos/16384.0*uTile;gl_Position=uVP*vec4(p,aH*0.1*uZ,1.0);vCol=aCol;}';
    const fs='#version 300 es\nprecision mediump float;in vec3 vCol;out vec4 o;\nvoid main(){o=vec4(vCol,1.0);}';
    const p=gl.createProgram();gl.attachShader(p,bShader(gl,gl.VERTEX_SHADER,vs));gl.attachShader(p,bShader(gl,gl.FRAGMENT_SHADER,fs));
    gl.bindAttribLocation(p,0,'aPos');gl.bindAttribLocation(p,1,'aH');gl.bindAttribLocation(p,2,'aCol');gl.linkProgram(p);
    if(!gl.getProgramParameter(p,gl.LINK_STATUS))throw new Error(gl.getProgramInfoLog(p));
    BL.prog=p;BL.loc={vp:gl.getUniformLocation(p,'uVP'),off:gl.getUniformLocation(p,'uOff'),tile:gl.getUniformLocation(p,'uTile'),z:gl.getUniformLocation(p,'uZ')};
    bReport('layer gl ready');
  }
  function bStop(gl){for(const p of BL.pending.values())p.abort();BL.pending.clear();BL.queue=[];BL.readyBytes=0;
    if(BL.upload){if(BL.upload.vao)gl.deleteVertexArray(BL.upload.vao);if(BL.upload.vbo)gl.deleteBuffer(BL.upload.vbo);BL.upload=null;}}
  function bRemoved(gl){bStop(gl);FL.release(gl);TR.release(gl);for(const t of BL.tiles.values()){if(t.vao)gl.deleteVertexArray(t.vao);if(t.vbo)gl.deleteBuffer(t.vbo)}BL.tiles.clear();BL.order=[];BL.bytes=0;if(BL.prog)gl.deleteProgram(BL.prog);BL.prog=null;BL.gl=null}
  function bFetch(x,y,key){
    if(BL.pending.has(key)||BL.pending.size>=6)return;const f=BL.failed.get(key);if(f&&performance.now()-f<30000)return;
    const controller=new AbortController();BL.pending.set(key,controller);
    fetch('/__iosmaps/bldg/'+BZ+'/'+x+'/'+y,{signal:controller.signal}).then(r=>{if(!r.ok)throw new Error('HTTP '+r.status);return r.arrayBuffer()})
      .then(buf=>{if(controller.signal.aborted||BL.pending.get(key)!==controller)return;
        if(!BL.wanted.has(key)){BL.pending.delete(key);return;}
        if(buf.byteLength%12||BL.readyBytes+buf.byteLength>64000000)throw new Error('Building preparation budget or vertex layout');
        BL.readyBytes+=buf.byteLength;BL.queue.push({key,buf,controller,offset:0,vao:null,vbo:null,count:buf.byteLength/12});nudge()})
      .catch(e=>{if(BL.pending.get(key)===controller)BL.pending.delete(key);if(e.name!=='AbortError'){BL.failed.set(key,performance.now());bReport('tile '+key+' fail '+(e&&e.message))}})}
  // Purpose: share the Flyover time/byte policy without draining the whole building queue in one frame.
  // Invocation: standard-map custom render pass. Contract: publish a tile only after its complete VBO upload;
  // obsolete work is released, current-view GPU tiles survive eviction; ready bytes stay under64MB,
  // active GPU bytes under the shared400MB ceiling. Mode changes release the inactive GPU cache.
  // Verification: production JS parser and real-data rendering checks; phone frame pacing pending.
  function bUpload(gl){
    const start=performance.now();let bytes=0,blocked=false;const limit=IosFlyoverRenderer.limits;
    while((BL.upload||BL.queue.length)&&performance.now()-start<limit.uploadMs&&bytes<limit.uploadBytes){
      const job=BL.upload||(BL.upload=BL.queue.shift()),{key,buf,count}=job;
      if(!BL.wanted.has(key)||job.controller.signal.aborted){if(job.vao)gl.deleteVertexArray(job.vao);if(job.vbo)gl.deleteBuffer(job.vbo);BL.readyBytes-=buf.byteLength;BL.pending.delete(key);BL.upload=null;continue;}
      if(!job.vbo&&count){
        for(const old of BL.order.slice()){if(BL.bytes+buf.byteLength<=limit.gpu&&BL.tiles.size<64)break;if(BL.wanted.has(old))continue;
          const t=BL.tiles.get(old);if(t){gl.deleteVertexArray(t.vao);gl.deleteBuffer(t.vbo);BL.bytes-=t.bytes;BL.tiles.delete(old);}BL.order=BL.order.filter(k=>k!==old);}
        if(BL.bytes+buf.byteLength>limit.gpu){bReport('building GPU budget retains visible tiles');blocked=true;break;}
        job.vao=gl.createVertexArray();gl.bindVertexArray(job.vao);job.vbo=gl.createBuffer();gl.bindBuffer(gl.ARRAY_BUFFER,job.vbo);gl.bufferData(gl.ARRAY_BUFFER,buf.byteLength,gl.STATIC_DRAW);
        gl.enableVertexAttribArray(0);gl.vertexAttribPointer(0,2,gl.SHORT,false,12,0);gl.enableVertexAttribArray(1);gl.vertexAttribPointer(1,1,gl.UNSIGNED_SHORT,false,12,4);
        gl.enableVertexAttribArray(2);gl.vertexAttribPointer(2,3,gl.UNSIGNED_BYTE,true,12,8)}
      if(count){const length=Math.min(Math.floor(limit.chunk/12)*12,buf.byteLength-job.offset,limit.uploadBytes-bytes);
        gl.bindBuffer(gl.ARRAY_BUFFER,job.vbo);gl.bufferSubData(gl.ARRAY_BUFFER,job.offset,new Uint8Array(buf,job.offset,length));job.offset+=length;bytes+=length;}
      if(job.offset===buf.byteLength){BL.tiles.set(key,{vao:job.vao,vbo:job.vbo,count,bytes:buf.byteLength});BL.bytes+=buf.byteLength;BL.order.push(key);
        BL.readyBytes-=buf.byteLength;BL.pending.delete(key);BL.upload=null;BL.loaded++;}
    }
    if(!blocked&&(BL.upload||BL.queue.length))nudge();
  }
  // Purpose: one camera transform for both custom geometry modes, supplied by the actual map render callback.
  // Contract: bounds origin is left/bottom in north-down map units; geometry uses north-up local coordinates.
  // Verification: same matrix convention already measured against the map renderer; new port UI pending.
  function geometryFrame(gl,c){
    const b=c&&c.bounds;if(!b||!b.size||!b.origin)return null;const H=b.size.height;if(!(H>0))return null;
    const cx=b.origin.x+b.size.width/2,cy=b.origin.y-H/2,cyUp=1-cy,d=H*0.5/Math.tan(c.fovy/2);
    const vp=bMul(bPersp(c.fovy,c.aspect,0.15*d,Math.max(2.3*d,600/40075017)),bMul(bMul(bT(0,0,-d),bRX(-c.pitch)),bRZ(c.rotation)));
    return {cx,cy,cyUp,distance:d,heightWorld:H,widthWorld:b.size.width,near:0.15*d,vp,pitch:c.pitch,rotation:c.rotation,width:gl.drawingBufferWidth,height:gl.drawingBufferHeight};
  }
  // Purpose/Visual: standard3D uses solid buildings; satellite/hybrid3D uses textured Flyover plus splats.
  // Invocation: one shared custom pass below Icons/Labels. Contract: default-off/2D/pause do no uploads or draws;
  // restore foreign GL bindings/state and clear our depth before later icons, preserving their visibility.
  // Verification: source/syntax and real-tile checks; Android UI and performance acceptance pending.
  function bRender(gl,c,now){
    const enabled=state.renderingActive&&state.buildingsEnabled&&state.pitch>1;
    const satellite=state.map?.mapType==='satellite'||state.map?.mapType==='hybrid';
    FL.setActive(enabled&&satellite);
    if(!enabled||satellite){bStop(gl);TR.stop();}
    // Purpose/Invocation: inactive 2D frames perform only pending resource cleanup, with no GL state queries.
    // Contract: retire only our resources after preceding passes restored host bindings; active draws restore state.
    // Visual: regular Apple map panning has no custom 3D pass. Verification: browser touch/GL-call counts.
    if(!enabled){FL.collect(gl);return;}
    if(!BL.prog)return;
    const saved=IosFlyoverRenderer.saveState(gl);let drew=false;
    try{
      const mode=satellite?'flyover':'buildings';
      if(BL.mode!==mode){
        if(satellite){for(const t of BL.tiles.values()){gl.deleteVertexArray(t.vao);gl.deleteBuffer(t.vbo);}BL.tiles.clear();BL.order=[];BL.bytes=0;TR.release(gl);}
        else FL.release(gl);
        BL.mode=mode;
      }
      FL.collect(gl);if(!enabled)return;
      const frame=geometryFrame(gl,c);if(!frame)return;
      if(satellite){drew=true;FL.render(gl,frame,Number.isFinite(now)?now:performance.now());return;}
      const {cx,cy,cyUp,distance:d,heightWorld:H,vp:VP}=frame;if(H>4/BN)return;
      const reach=Math.min(2.3*d+Math.hypot(frame.widthWorld,H)/2,3/BN),r=Math.ceil(reach*BN),tx=Math.floor(cx*BN),ty=Math.floor(cy*BN);
      BL.wanted=new Set();for(let dy=-r;dy<=r;dy++)for(let dx=-r;dx<=r;dx++){const y=ty+dy;if(y>=0&&y<BN)BL.wanted.add(((tx+dx)%BN+BN)%BN+'/'+y);}
      for(const key of BL.failed.keys())if(!BL.wanted.has(key))BL.failed.delete(key);
      bUpload(gl);drew=true;
      const lat=Math.atan(Math.sinh(Math.PI*(1-2*cy)));
      gl.useProgram(BL.prog);gl.uniformMatrix4fv(BL.loc.vp,false,new Float32Array(VP));gl.uniform1f(BL.loc.tile,1/BN);gl.uniform1f(BL.loc.z,1/(40075016.686*Math.cos(lat)));
      gl.enable(gl.DEPTH_TEST);gl.depthFunc(gl.LEQUAL);gl.depthMask(true);gl.clearDepth(1);gl.clear(gl.DEPTH_BUFFER_BIT);gl.disable(gl.CULL_FACE);gl.disable(gl.BLEND);
      let drawn=0;
      for(let dy=-r;dy<=r;dy++)for(let dx=-r;dx<=r;dx++){const x=tx+dx,y=ty+dy;if(y<0||y>=BN)continue;const xx=((x%BN)+BN)%BN,key=xx+'/'+y,t=BL.tiles.get(key);
        if(!t){bFetch(xx,y,key);continue}if(!t.count)continue;
        const ox=x/BN-cx,oy=(1-(y+1)/BN)-cyUp;if(!bInView(VP,ox,oy,1/BN,1000/(40075016.686*Math.cos(lat))))continue;
        gl.uniform2f(BL.loc.off,ox,oy);gl.bindVertexArray(t.vao);gl.drawArrays(gl.TRIANGLES,0,t.count);drawn++}
      TR.render(gl,frame,BL.pending.size>0);
      gl.disable(gl.DEPTH_TEST);
      if(drawn!==BL.drawn){BL.drawn=drawn;bReport('drawn tiles='+drawn+' r='+r+' pitch='+(c.pitch*180/Math.PI).toFixed(1))}
    }catch(e){if(BL.err++<3){bReport('render error '+(e&&e.message));bridge()?.onError('3D rendering unavailable',String(e&&e.message||e))}}
    finally{IosFlyoverRenderer.restoreState(gl,saved,drew)}
  }
  // Is any of a building tile in the picture? Its box: the tile plus an eighth on each side (border buildings reach ~0.1 past the edge,
  // bldg142.hpp) and 1000 m high. False only when all 8 corners lie beyond the same side of the picture or behind the camera.
  function bInView(m,x,y,size,high){
    const out=[0,0,0,0,0];
    for(let i=0;i<8;i++){const px=x+(i&1?1.125:-0.125)*size,py=y+(i&2?1.125:-0.125)*size,pz=i&4?high:0;
      const cx=m[0]*px+m[4]*py+m[8]*pz+m[12],cy=m[1]*px+m[5]*py+m[9]*pz+m[13],w=m[3]*px+m[7]*py+m[11]*pz+m[15];
      if(cx<-w)out[0]++;if(cx>w)out[1]++;if(cy<-w)out[2]++;if(cy>w)out[3]++;if(w<=0)out[4]++;}
    return !out.includes(8);
  }
  function installBuildings(m){
    if(BL.layer)return;if(!window.mapkit||!mapkit.WebGLLayer||!mapkit.MapLayer){bReport('no WebGLLayer api');return}
    try{BL.layer=new mapkit.WebGLLayer({added:bAdded,removed:bRemoved,render:bRender},{});m.addLayerAbove(BL.layer,mapkit.MapLayer.Buildings);bReport('layer added')}
    catch(e){BL.layer=null;bReport('layer fail '+(e&&e.message))}
  }
  // Purpose/Invocation: button bridge switches our pass and redraws immediately, even while pitch animates.
  // Contract: no layer deletion/recreation; only the latest Boolean intent controls bRender.
  // Verification: source/parser checks; Android UI pending.
  function setBuildings3DEnabled(enabled){state.buildingsEnabled=!!enabled;if(!enabled){FL.lastError='';bridge()?.onGeometryReady()}nudge()}
  // Purpose/Invocation: Activity pause/resume stops queued work and restarts from the latest camera.
  // Contract: no catch-up frame queue; completed GPU/native cache entries remain reusable.
  // Verification: lifecycle/source checks; device background/resume acceptance pending.
  function setRenderingActive(active){state.renderingActive=!!active;if(!active){cancelAnimationFrame(nudgeFrame);nudgeFrame=0;FL.setActive(false)}else nudge()}
  // Purpose/Invocation: native memory/thermal samples update shared Flyover budgets outside the draw callback.
  // Contract: bounded validated values only; planner drops prefetch under pressure and uses the latest camera.
  // Visual/Verification: preserve visible detail; resource arithmetic and browser pressure-plan checks.
  function setFlyoverResources(resources){FL.configureResources(resources);nudge()}
  function setMapType(type){if(state.map)state.map.mapType=['standard','satellite','hybrid'].includes(type)?type:'standard'}
  // Sheet layout reports obstruction only. Global padding would reposition the live map on close.
  // Explicit setCamera/fitItems consume this value; sheet movement itself has no camera side effects.
  function setBottomPadding(p){state.bottomPadding=Math.max(0,Number(p)||0)}
  // Frame search favourites too, without including unrelated saved locations in the camera fit.
  // The map's own padding (setCamera) already keeps the card's room free; only what it lacks is added here.
  function fitItems(){if(!state.map)return;const items=state.routeOverlays.length?state.routeOverlays:state.browseAnnotations.concat((state.browseFavouriteIds||[]).map(id=>state.favouriteAnnotations.get(id)).filter(Boolean));if(items.length)state.map.showItems(items,{animate:true,padding:new mapkit.Padding(100,24,Math.max(0,(state.bottomPadding||0)-(state.map.padding?.bottom||0))+32,24)})}
  // Centre and zoom in one animation: setCameraDistanceAnimated right after setCenterAnimated is dropped (measured 1794 m instead of 116 m).
  function showRegion(p){const cos=Math.max(0.2,Math.cos(p.latitude*Math.PI/180)),lon=360*innerWidth/256*p.distance/(40000000*cos);state.map.setRegionAnimated(new mapkit.CoordinateRegion(new mapkit.Coordinate(p.latitude,p.longitude),new mapkit.CoordinateSpan(lon*cos*0.1,lon)),!!p.animated)}
  function setCamera(p){if(!state.map||!p)return;setBottomPadding(Number(p.bottomPadding)||state.bottomPadding||0);state.map.setPadding(new mapkit.Padding(0,0,state.bottomPadding,0),false);if(p.exact){showRegion(p);return}state.map.setCenterAnimated(new mapkit.Coordinate(p.latitude,p.longitude),!!p.animated);if(Number.isFinite(p.distance))state.map.setCameraDistanceAnimated(p.distance,!!p.animated);if(Number.isFinite(p.rotation))state.map.setRotationAnimated(p.rotation,!!p.animated)}
  function reportReady(){if(state.map)bridge()?.onReady()}
  // Purpose/Invocation: allow closer pinch zoom whenever the consumer map attaches, including reloads.
  // Contract: use MapKit's supported zero minimum; retain its renderer clamp and default maximum distance.
  // Visual: maps reach zoom24; the native bootstrap adapter also enables Apple's higher-zoom imagery sources.
  // Verification: live touch pinch reaches24 with fresh satellite/hybrid imagery requests and zoom-out checks.
  function install(){viewport();const m=window.mapkit?.maps?.[0];if(!m){if(++state.attempts<900)requestAnimationFrame(install);else bridge()?.onError('Consumer map','Timed out waiting for maps.apple.com renderer');return}state.map=m;m.cameraZoomRange=new mapkit.CameraZoomRange({minCameraDistance:0});installBuildings(m);m.isScrollEnabled=true;m.isZoomEnabled=true;m.isRotationEnabled=true;m.showsCompass=mapkit.FeatureVisibility.Visible;m.addEventListener('select',e=>{if(Number.isInteger(e.overlay?.__consumerRouteIndex)){bridge()?.onRoute(e.overlay.__consumerRouteIndex);return}const a=e.annotation||m.selectedAnnotation;if(!a||droppedPin(a))return;const browse=state.browseAnnotations.includes(a)||state.favouriteAnnotations.get(a.__consumerId)===a;if(a!==state.pin){if(state.pinOwned)releasePin();state.pin=a;state.pinOwned=a===state.appPin}emitSelection(a,urlPlaceId(),30,state.pinOwned?'app-marker':(browse?'apple-browse-marker':'apple-place'))});m.addEventListener('region-change-start',startTracking);m.addEventListener('region-change-end',()=>{stopTracking();publishCamera()});const target=document.querySelector('#shell-map')||document.body;target.addEventListener('pointerdown',e=>{state.pointer={x:e.clientX,y:e.clientY};state.gestureSent=false},true);target.addEventListener('pointermove',e=>{if(!state.pointer)return;const d=Math.hypot(e.clientX-state.pointer.x,e.clientY-state.pointer.y);if(d>6&&!state.gestureSent){state.gestureSent=true;bridge()?.onGesture()}},true);target.addEventListener('pointerup',()=>{state.pointer=null},true);watchLongPress(m);bridge()?.onCamera(JSON.stringify({event:'controls',scroll:m.isScrollEnabled,zoom:m.isZoomEnabled,rotation:m.isRotationEnabled,compass:String(m.showsCompass)}));publishCamera();bridge()?.onReady()}
  addEventListener('resize',viewport);visualViewport?.addEventListener('resize',viewport);
  window.__consumerNavAdapter={setPin,setBrowsePlaces,setFavouritePlaces,setUserLocation,setNavigationPose,setNavigationManeuver,clearNavigation,setRoutes,clearRoutes,setRouteProgress,setMapType,setPitch,setBuildings3DEnabled,setRenderingActive,setFlyoverResources,setCamera,setBottomPadding,fitItems,reportReady};
  install();
})()
""".trimIndent()
