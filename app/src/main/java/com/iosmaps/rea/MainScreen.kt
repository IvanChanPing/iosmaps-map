package com.iosmaps.rea

import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.border
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.zIndex
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.Crossfade
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.AnchoredDraggableDefaults
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.lerp
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.geometry.Rect

/**
 * MainScreen — iOS Maps main screen with basic behaviour (card drag/detents, search field,
 * Map Modes picker, location button). No advanced features.
 *
 * Layout (back to front): full-bleed map ([mapLayer]) → floating controls stacked bottom-trailing
 * above the card (map-mode, user-location) → home card at the small detent holding the search
 * header (search field + profile button) and the Places section with its always-present Add tile.
 *
 * Value sources: REA-verified values live in [Verified] / [MapsUiSpacing] with the journal checklist
 * ID (H01…C02) they close. Every value REA has NOT yet resolved is in [Provisional] — that object is
 * the fix-up queue; replace each entry as its REA trace lands, never add guesses elsewhere.
 * Icons are the ORIGINAL CoreGlyphs raster previews (weight 4 cache; controls request weight 5 —
 * open obligation in codex-review/main-screen-original-symbols.json).
 * Screenshot layout (default since 2026-11-29): floating capsule search bar above the nav bar, binoculars
 * bottom-left and the map/location pill bottom-right just above it, liquid-glass look (IosChrome.glass),
 * place card when a result is selected, floating Map Modes panel with Traffic/Labels (IosChrome).
 * Status: source only, not compiled, not rendered anywhere yet. Diagnostics: DiagLog (imelog/iosmaps-map).
 */

/** REA-verified values (logical points used 1:1 as dp). See docs/IOSMAPS_REA_JOURNAL.md checklist. */
private object Verified {
    const val mediumDetentFraction = 0.44999998807907104 // H01 floor(windowHeight*0.45), EnableHalfHeightChromeCards default true
    val searchFieldCorner = 10.dp                        // H02 rea-main-search-insets
    val headerVerticalInset = 16.dp                      // H02 rea-searchbar-inset-constants
    const val placeholder = "Maps"                       // H04 user 2026-11-29: "change to just say maps" (REA loc key AppleMaps = "Apple Maps")
    val placeholderColor = Color.Black.copy(alpha = 0.40f) // H04 SearchBarPlaceHolderColorKey (light)
    val profileButton = 44.dp                            // H05 rea-search-view-load, radius 22
    val profileContentInset = 3.dp                       // H05
    val profileSymbol = 36.dp                            // H05 person.crop.circle 36pt
    val systemGray = Color(0xFF8E8E93)                   // H05 logged-out tint systemGray
    const val placesTitle = "Places"                     // H06 [Proactive Tray] Places Section
    val sectionTitleSize = 15.sp                         // H06 system15Semibold (phone)
    val sectionFirstTopMargin = 1.dp                     // H06 compact first section
    val sectionBottomMargin = 10.dp                      // H06 phone
    const val addTitle = "Add"                           // H08 [Proactive Tray] Add Pin
    val sectionLaterTopMargin = 26.dp                    // H06 later sections, phone (rea-header-top-margin)
    const val recentsTitle = "Recents"                   // H09 [Proactive Tray] Recents Section
    const val recentsEmptyTitle = "Nothing Here Yet"     // H09 Empty State Title [Recents]
    const val recentsEmptyBody = "As you view places, routes, or guides, this space will fill up." // H09 Empty State Description [Recents]
    const val guidesTitle = "Your Guides"                // H10 [Proactive Tray] Guides Section
    const val mapModesTitle = "Map Modes"                // C01 [Map Mode Picker] Map Modes
    val controlSymbolPoint = 18.dp                       // C01/C02 FloatingControlsOverlay._pointSize
    val controlTint = Color.Black.copy(alpha = 0.56f)    // C01 FloatingControlsTintColor (light)
    val userLocationTint = Color(0xFF0088FF)             // C02 FloatingControlsUserLocationTintColor (light)
    val controlEdgeInset = 16.dp                         // C01 FUN_1000e663c: idiom==5(Mac) ? 8 : 16 (phone 16)
    // H01 ContainerViewController.topEdgePadding (phone) = statusBarHeight + FUN_1000e663c (16): top gap of the large card.
    val pinnedColumnsBySize = intArrayOf(3, 4, 5, 6, 7, 8) // H07 MapsDesign ColumnViews.Home.pinnedViewConfig per ContainerSize
}

/**
 * Branch decisions taken so the screen can be assembled (Claude 2026-11-29). Each is a real code
 * branch; only the runtime selector is not yet read. Revisit if REA shows the other branch.
 */
private object Decided {
    // UIKit _UISolariumEnabled = featureBit && v != 6 → iOS 27 default design. MapsTheme then gives
    // card radius 32 and button radius 24; FloatingControlsOverlay._buttonSize = 2 × radius = 48.
    val cardCorner = 32.dp
    val controlButton = 48.dp
    // FloatingControlsOverlay._alignStackToBottom (scene-style helper on phone): bottom-aligned branch →
    // trailing stack bottom == overlay layout-guide bottom (constant 0), top >= guide.top + 2 × edge inset.
    val controlsAboveCard = 0.dp
    // Compact phone ContainerSize taken as index 1 of pinnedColumnsBySize (4 columns).
    const val pinnedColumnIndex = 1
}

/**
 * SwiftUI `Animation.default` (iOS 17+) per Apple docs (documentation/swiftui/animation/default JSON):
 * response 0.55 s, dampingFraction 1.0 (critically damped, no overshoot), blendDuration 0.
 * Used by the pinned-places row bodies (HomePinnedItemCarouselRow / HomePinnedItemShelfView call
 * SwiftUI Animation.default — REA rea-home-pinned-carousel-body / rea-home-pinned-shelf-body).
 * Reproduced as a tween whose easing IS the critically damped curve x(t)=1-(1+ωt)e^(-ωt), ω=2π/0.55,
 * normalised over 808 ms (99.9 % settled) — no physics spec.
 */
internal object SwiftUiDefaultMotion {
    private const val omega = 2.0 * PI / 0.55
    const val durationMs = 808
    private const val endSeconds = durationMs / 1000.0
    private val norm = 1.0 - (1.0 + omega * endSeconds) * exp(-omega * endSeconds)
    val easing = Easing { fraction ->
        val t = fraction.toDouble() * endSeconds
        ((1.0 - (1.0 + omega * t) * exp(-omega * t)) / norm).toFloat()
    }
}

/** NOT yet resolved by REA. Each line is a TODO-REA item; keep the checklist ID when replacing. */
private object Provisional {
    val cardSideInset = 0.dp          // H01 candidate ContainerViewController.edgePadding=22 (styles 0/1/4/6) — not yet tied to card frame
    val cardColor = Color.White       // H01 card material unresolved (glass comes last)
    val searchFieldHeight = 36.dp     // H02 UIKit searchFieldHeight — external selector trace in progress
    val searchFieldColor = Color(0x1F767680) // H02 field background owner unresolved
    val placeholderSize = 17.sp       // H04 UIKit search font metrics unresolved
    val magnifier = 17.dp             // H03 UIKit search glyph caller/size unconfirmed
    val profileGap = 8.dp             // H02 "accessory width + 8" applied as gap between field and button
    val controlColor = Color.White    // C01 background material unresolved (glass comes last)
    val controlTrailingInset = Verified.controlEdgeInset // C01 stack trailing == layout-guide trailing; guide inset unresolved
    val pinnedGap = 8.dp              // H07 column gap unresolved (PinnedTile body stores 12.0 first field — role unconfirmed)
    val addTileColor = Color(0x1F767680) // H08 tile icon comes from addPinnedStyleAttributes — image unresolved
    val addTitleSize = 13.sp          // H08 tile title font unresolved
    val addSymbolSize = 18.dp        // H08 presentation choice; original GEO feature-icon configuration remains unresolved
    const val detentAnimMs = 300      // H01 detent transition timing unresolved
    const val keyboardCloseWaitMs = 350L // preserve existing IME-first close cap; timeout is not proof of IME completion
    val emptyTitleSize = 15.sp        // H09 empty-state fonts unresolved
    val emptyBodySize = 13.sp         // H09
    val scrimColor = Color(0x33000000) // C01 picker presentation unresolved
    val pickerTitleSize = 17.sp       // C01 picker title font unresolved
    val pickerIcon = 24.dp            // C01 picker icon size unresolved
}

/** C01 map modes. Icons = FloatingControlsOverlay._mapModeButtonImageNameForCurrentMapType names; titles = loc strings. */
enum class MapMode(val icon: Int, val title: String) {
    Explore(R.drawable.sf_map_fill, "Explore"),
    Driving(R.drawable.sf_car_fill, "Driving"),
    Transit(R.drawable.sf_tram_fill, "Transit"),
    Satellite(R.drawable.sf_globe_americas_fill, "Satellite"),
}

/** C02 user-location button states 0/1/2 → location / location.fill / location.north.line.fill (rea-user-location-button). */
enum class LocationState(val icon: Int) {
    Off(R.drawable.sf_location),
    Following(R.drawable.sf_location_fill),
    Heading(R.drawable.sf_location_north_line_fill),
}

/**
 * Basic behaviour only (user 2026-11-29: no advanced features):
 * - card has small, medium and large layouts; Compose owns drag/fling with an explicit tween;
 * - floating controls fade as the card grows: alpha = 1 − progress (IOSChromeViewController
 *   _updateOverlayVisibilityWithCurrentContainerStyle:progress:);
 * - tapping the search field expands the card and opens the keyboard; Back collapses;
 * - map-mode button opens the "Map Modes" picker; location button is handled by the caller.
 * Purpose: include the search-only small card in the main-screen composition.
 * Invocation: MainActivity hosts this screen; dragging the home card down reaches the small layout.
 * Contract: REA rea-main-height-for-layout (ev_e064e1e8dcfa71175e1d021d2cd903dab3546d8aff000deb712f4f3c02621f72)
 * defines small height as measured header height plus bottomSafeOffset. Android navigation-bar
 * insets supply the host safe offset. Until the header is measured, the existing medium layout
 * remains the lower bound. Container changes clamp all heights; no negative range or zero division.
 * AnchoredDraggableState owns position and animation interruption. The nested-scroll connection
 * expands the card before upward body scrolling and collapses it only after downward body scrolling
 * is exhausted. Header drags and body flings share the same Foundation 1.10.0 fling behavior.
 * Visual: the small card retains search/profile above the system navigation area; controls track
 * its top edge using placement offset, keeping their measurement independent of card height.
 * Medium and large retain the home sections. Each visible entry starts at Small in both layouts;
 * the Activity's searchResetGeneration recreates only transient search/sheet state, not saved history.
 * Verification: source geometry and Kotlin syntax only; original gesture thresholds, Android
 * type correctness, rendered safe-area equivalence and exact iOS motion remain unverified.
 * Picker motion: the existing Map Modes panel slides from/to its own height while its backdrop
 * fades. AnimatedVisibility owns both lifetimes so dismiss/select/Back can finish their exit.
 * This uses the existing provisional tween timing, not an asserted original Maps transition.
 */
@Composable
fun MainScreen(
    mapMode: MapMode,
    locationState: LocationState,
    onMapModeSelected: (MapMode) -> Unit,
    onLocationTap: () -> Unit,
    searchResetGeneration: Long = 0L,
    weather: WeatherNow? = null, // HomeExtras weather badge data (null = badge hidden)
    onMapBottomInset: (Float) -> Unit = {}, // MapChrome: card height (dp) the map pads so Google's logo stays visible
    onDirectionsBounds: (Rect?) -> Unit = {},
    onMapLeadingBounds: (Rect) -> Unit = {},
    trafficOn: Boolean = false,             // Map Modes panel Traffic switch
    labelsOn: Boolean = true,               // Map Modes panel Labels switch
    onTrafficChange: (Boolean) -> Unit = {},
    onLabelsChange: (Boolean) -> Unit = {},
    mapLayer: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottomSafeOffset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val focus = LocalFocusManager.current
    // [C6b/B05] Purpose: Directions owns input through its exit, not just while logically open.
    // Contract: explicit open state plus transition lifetime; hidden home content stays composed but unplaced.
    // Invocation: open/Close/Back. Visual: home returns only after the slide completes, with retained state.
    // Verification: source/syntax review; real touch, focus and accessibility acceptance pending.
    val directionsVisibility = remember { MutableTransitionState(false) }
    val directionsOpen = Directions.place != null
    // Purpose: report settled panel obstruction in window coordinates without per-frame camera updates.
    // Invocation: panel placement and transition completion; null restores home padding only after exit.
    // Contract: retain coordinates, not animated bounds state; attached/idle checks guard measurement.
    // Verification: source review; real resize/IME/entry/exit acceptance pending.
    val directionsCoordinates = remember { arrayOfNulls<LayoutCoordinates>(1) }
    LaunchedEffect(directionsOpen, directionsVisibility.isIdle) {
        if (directionsVisibility.isIdle) {
            if (!directionsOpen && !directionsVisibility.currentState) onDirectionsBounds(null)
            else if (directionsOpen && directionsVisibility.currentState) {
                directionsCoordinates[0]?.takeIf { it.isAttached }?.let { onDirectionsBounds(it.boundsInWindow()) }
            }
        }
    }
    SideEffect { directionsVisibility.targetState = directionsOpen }
    val homeEnabled = !directionsOpen && !directionsVisibility.currentState && !directionsVisibility.targetState && directionsVisibility.isIdle
    LaunchedEffect(directionsOpen) { focus.clearFocus(force = true) }
    var query by remember(searchResetGeneration) { mutableStateOf("") }
    var searching by remember(searchResetGeneration) { mutableStateOf(false) }
    var modePickerOpen by remember { mutableStateOf(false) }
    var measuredHeaderHeightPx by remember { mutableStateOf<Int?>(null) }
    // Keyboard-close waiting reads the live inset in snapshotFlow, not in screen composition on every
    // keyboard animation frame. Layout still uses imePadding. Source-checked; visual jitter unverified.
    val imeInsets = WindowInsets.ime

    BoxWithConstraints(Modifier.fillMaxSize()) {
        mapLayer()
        CollectionPickerHost() // independent of action-pill exit/keyboard-driven sheet geometry
        PlaceMoreHost() // same stable host lifetime for Share/Copy/membership actions
        val large = (maxHeight.value - (statusBarTop.value + Verified.controlEdgeInset.value)).coerceAtLeast(0f) // topEdgePadding
        val preferredMedium = floor(maxHeight.value * Verified.mediumDetentFraction).toFloat().coerceIn(0f, large)
        val small = measuredHeaderHeightPx?.let { headerPx ->
            (headerPx / density.density + (if (DevFlags.screenshotLayout) 0f else bottomSafeOffset.value)).coerceIn(0f, large)
        } ?: preferredMedium
        val medium = preferredMedium.coerceIn(small, large)
        // Where the place card's top sits at Medium, so an airport list opens at the same height (AirportCategorySheet).
        val floating = if (DevFlags.screenshotLayout && DevFlags.placeInSheet)
            (ExtrasProvisional.floatingInset.value + bottomSafeOffset.value) * (1f - if (large > small) (medium - small) / (large - small) else 0f) else 0f
        val geometryRoot = androidx.compose.ui.platform.LocalView.current.rootView
        Box(Modifier.fillMaxSize().onGloballyPositioned { c ->
            val at = IntArray(2); geometryRoot.getLocationOnScreen(at)
            AirportSheetAnchor.mediumTopScreenPx = at[1] + c.boundsInWindow().bottom - (medium + floating) * density.density
        })
        val anchors = DraggableAnchors {
            HomeCardDetent.Small at -small * density.density
            HomeCardDetent.Medium at -medium * density.density
            HomeCardDetent.Large at -large * density.density
        }
        // Purpose: launch/reopen with search fully closed in either layout; dragging/tapping still expands.
        // Contract: reuse Foundation's initialized Small anchor; only the visible-entry key recreates state.
        // Verification: Foundation constructor source and syntax checks; actual startup pixels pending.
        val restDetent = HomeCardDetent.Small
        val cardState = remember(searchResetGeneration) { AnchoredDraggableState(restDetent, anchors) }
        SideEffect { cardState.updateAnchors(anchors, newTarget = cardState.targetValue) }
        val cardFlingBehavior = AnchoredDraggableDefaults.flingBehavior(
            state = cardState,
            animationSpec = tween(Provisional.detentAnimMs, easing = FastOutSlowInEasing),
        )
        // [C7/B04] Purpose: a newer user intent cancels only the keyboard-delayed close job.
        // Invocation: search/selection, direct drag Start and nested user scroll. Contract: main-thread
        // generation + Job cancellation; raw deltas/flings/anchors remain Foundation-owned, with no new coordinator.
        // Visual: preserve keyboard-first close and existing tween; no old close after reopening/dragging.
        // Verification: source/syntax only; close/reopen/drag races and IME timing need device acceptance.
        var pendingClose by remember { mutableStateOf<Job?>(null) }
        var closeGeneration by remember { mutableStateOf(0L) }
        fun cancelPendingClose() {
            val pending = pendingClose ?: return
            closeGeneration++
            pendingClose = null
            pending.cancel()
        }
        // Replacing the sheet owner invalidates its delayed close; no stale job may act on a new entry.
        DisposableEffect(cardState) { onDispose { cancelPendingClose() } }
        LaunchedEffect(searchResetGeneration) { focus.clearFocus(force = true) }
        val cardInteractions = remember { MutableInteractionSource() }
        var cardDragging by remember { mutableStateOf(false) }
        LaunchedEffect(cardInteractions) {
            try {
                cardInteractions.interactions.collect {
                    when (it) {
                        is DragInteraction.Start -> { cardDragging = true; cancelPendingClose() }
                        is DragInteraction.Stop, is DragInteraction.Cancel -> cardDragging = false
                    }
                }
            } finally { cardDragging = false }
        }
        LaunchedEffect(directionsOpen) { if (directionsOpen) cancelPendingClose() }
        val cardNestedScroll = rememberHomeCardNestedScroll(cardState, cardFlingBehavior, ::cancelPendingClose)
        // [C8c/B08] Read the moving offset only inside the frame, placement or drawing phase.
        fun visibleHeight() = (-cardState.requireOffset() / density.density).coerceIn(small, large)
        // DBG/drag (2026-11-29 "can only swipe, can't drag"): card height every 8 dp + whether a settle animation runs.
        LaunchedEffect(cardState) {
            snapshotFlow { (-cardState.offset / density.density / 8f).toInt() }
                .collect { DiagLog.post("DBG/drag card h=${it * 8}dp anim=${cardState.isAnimationRunning}") }
        }
        // Screenshot layout: progress runs over the whole rise (floating bar → full sheet) so the inset/sides close as it grows.
        val progressFrom = if (DevFlags.screenshotLayout) small else medium
        fun cardProgress() = if (large > progressFrom) ((visibleHeight() - progressFrom) / (large - progressFrom)).coerceIn(0f, 1f) else 0f
        // Purpose: fully transparent controls must not own touch, keyboard or accessibility actions.
        // Invocation: all three floating control groups as the home sheet reaches full height.
        // Contract: derive only the threshold in composition; keep measured space but skip hidden placement,
        // clear semantics and disable leaf actions. Existing placement/alpha animation reads stay deferred.
        // Visual: unchanged fade/position; no new visibility animation. Runtime input/focus acceptance pending.
        val controlsVisible by remember(cardState, density.density, small, large, progressFrom) {
            derivedStateOf { cardProgress() < 1f }
        }
        val controlsVisibility = Modifier.then(if (controlsVisible) Modifier else Modifier.clearAndSetSemantics {})
            .layout { measurable, constraints ->
                val control = measurable.measure(constraints)
                layout(control.width, control.height) { if (controlsVisible) control.place(0, 0) }
            }
        fun settle(target: HomeCardDetent) {
            val replacingClose = pendingClose != null
            cancelPendingClose()
            if (!replacingClose && cardState.targetValue == target && cardState.isAnimationRunning) return
            DiagLog.post("card settle target=${target.name}")
            scope.launch { cardState.animateTo(target, tween(Provisional.detentAnimMs, easing = FastOutSlowInEasing)) }
        }
        fun collapse() {
            cancelPendingClose()
            val generation = ++closeGeneration
            searching = false; query = ""; focus.clearFocus(); PlaceSearch.clear()
            // Keyboard down first, THEN the sheet (user 2026-11-29: overlapping animations lag). Max wait 350 ms.
            pendingClose = scope.launch {
                try {
                    withTimeoutOrNull(Provisional.keyboardCloseWaitMs) { snapshotFlow { imeInsets.getBottom(density) }.first { it == 0 } }
                    ensureActive()
                    if (generation != closeGeneration) return@launch
                    DiagLog.post("card settle target=${restDetent.name} (after keyboard)")
                    cardState.animateTo(restDetent, tween(Provisional.detentAnimMs, easing = FastOutSlowInEasing))
                } finally {
                    if (generation == closeGeneration) pendingClose = null
                }
            }
        }
        LaunchedEffect(DevFlags.screenshotLayout) { if (!searching) settle(restDetent) }
        // PlaceSearch: typing → suggestions after a 300 ms pause (skipped once results are on screen).
        LaunchedEffect(query) {
            delay(300)
            if (query.isNotBlank() && PlaceSearch.results.isEmpty()) PlaceSearch.autocomplete(query)
        }
        // Picking a result: keyboard down, card back to medium so the map pin is visible.
        // Map bottom padding follows the card's resting height (Large reports Medium: the map is hidden behind it).
        // Map padding only once the sheet has SETTLED (not at every threshold crossed mid-drag). Hypothesis 2026-11-29:
        // mid-drag googleMap.setPadding re-lays-out the map and drops frames ("can only swipe, can't drag").
        LaunchedEffect(cardState.settledValue, small, medium, DevFlags.screenshotLayout, PlaceSearch.selectedId) {
            val h = when (cardState.settledValue) { HomeCardDetent.Small -> small; else -> medium }
            onMapBottomInset(h + if (DevFlags.screenshotLayout) ExtrasProvisional.floatingInset.value + bottomSafeOffset.value else 0f)
        }
        LaunchedEffect(PlaceSearch.selectedId) {
            if (PlaceSearch.selectedId != null) {
                focus.clearFocus(); searching = false
                // in-sheet mode: the sheet becomes the place card at medium; separate mode: sheet back to the bar
                settle(if (DevFlags.placeInSheet) HomeCardDetent.Medium else restDetent)
            }
        }
        // The hidden card under an airport list must not be taller than the list: it would catch taps meant for the map.
        LaunchedEffect(AirportCategoryReturn.sheetOpen) {
            if (AirportCategoryReturn.sheetOpen && cardState.targetValue == HomeCardDetent.Large) settle(HomeCardDetent.Medium)
        }

        LaunchedEffect(cardState.targetValue) {
            if (cardState.targetValue != HomeCardDetent.Large) {
                searching = false
                focus.clearFocus()
            }
        }
        // Purpose/Invocation: Android Back dismisses a selected place, then any expanded search sheet before exit.
        // Contract: include the medium/results detent after X; the collapsed home state keeps normal Activity Back.
        // Visual/Verification: selection closes first, results collapse next; callback/state paths source-reviewed.
        BackHandler(enabled = modePickerOpen || searching || PlaceSearch.selectedId != null || cardState.targetValue != restDetent) {
            if (modePickerOpen) modePickerOpen = false
            else if (AirportCategoryReturn.tryReturn(PlaceSearch.selectedId)) Unit // opened from an airport list: back to that list
            else if (DevFlags.placeInSheet && PlaceSearch.selectedId != null) PlaceSearch.deselect() // back to results (previous build)
            else collapse()
        }

        val shot = DevFlags.screenshotLayout
        val aboveCard = if (shot) ExtrasProvisional.controlsGap else Decided.controlsAboveCard
        // Chrome (binoculars, right pill, pills) follows whichever card is on top: bar/sheet or the place card.
        val shownPlace = if (DevFlags.placeInSheet) null else PlaceSearch.selectedPlace // separate-card mode only
        var placeCardPx by remember { mutableStateOf(0) }
        // Purpose/Contract: chrome follows both cards through layout-phase reads, including measured place
        // height. No placeCardPx read during composition. Visual: preserve existing offsets and alpha curve.
        // Invocation: offset/graphicsLayer lambdas below. Verification: source/syntax; runtime profiling pending.
        fun chromeBase(): Dp {
            val progress = cardProgress()
            val floatInset = if (shot) ExtrasProvisional.floatingInset * (1f - progress) else 0.dp
            val navLift = if (shot) bottomSafeOffset * (1f - progress) else 0.dp
            val placeTop = if (shownPlace != null) with(density) { placeCardPx.toDp() } + ExtrasProvisional.floatingInset + bottomSafeOffset else 0.dp
            return maxOf(visibleHeight().dp + floatInset + navLift, placeTop)
        }

        FloatingControls(
            mapMode = mapMode,
            locationState = locationState,
            onMapModeTap = { modePickerOpen = true; DiagLog.post("map-mode picker open") },
            onLocationTap = onLocationTap,
            enabled = controlsVisible,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .then(controlsVisibility)
                .padding(end = Provisional.controlTrailingInset)
                .offset { IntOffset(0, (-(chromeBase() + aboveCard)).roundToPx()) }
                .graphicsLayer { alpha = 1f - cardProgress(); clip = alpha < 1f },
        )

        // lookAroundButton — white 48-pt circle with binoculars, bottom-left above the card (HomeExtras).
        LookAroundButton(
            Modifier
                .align(Alignment.BottomStart)
                .then(controlsVisibility)
                // Purpose: measure the actual leading control column for SDK logo clearance.
                // Invocation: layout changes; window bounds share the Directions/MapView conversion contract.
                // Verification: source geometry only; rendered logo clearance remains pending.
                .onGloballyPositioned { onMapLeadingBounds(it.boundsInWindow()) }
                .padding(start = Verified.controlEdgeInset)
                .offset { IntOffset(0, (-(chromeBase() + aboveCard)).roundToPx()) }
                .graphicsLayer { alpha = 1f - cardProgress(); clip = alpha < 1f },
            enabled = controlsVisible,
        )
        // leadingMapControls — compass + 2D/3D, bottom-LEFT stack above the Look Around button (REA order).
        LeadingMapControls(
            Decided.controlButton,
            pitchAllowed = true, // 2D/3D (buildings) button in both layouts
            enabled = controlsVisible,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .then(controlsVisibility)
                .padding(start = Verified.controlEdgeInset)
                .offset { IntOffset(0, (-(chromeBase() + aboveCard + ExtrasProvisional.lookAroundButton + ChromeProvisional.stackGap)).roundToPx()) }
                .graphicsLayer { alpha = 1f - cardProgress(); clip = alpha < 1f },
        )
        // searchHerePill / recenterPill — white capsules centred just above the card.
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .offset { IntOffset(0, (-(chromeBase() + Verified.controlEdgeInset)).roundToPx()) }
                .graphicsLayer { alpha = 1f - cardProgress(); clip = alpha < 1f },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(ChromeProvisional.stackGap),
        ) {
            // Search Here / Recenter pills removed (user 2026-11-30).
            BrowseVenuePill(Modifier) // "Browse JFK" while a place from an airport list is shown
        }
        // mapScaleBar — top centre, shown while zooming (MKScaleView in MapScaleChromeOverlay, topConstraint).
        MapScaleBar(
            Modifier
                .align(Alignment.TopCenter)
                .padding(top = statusBarTop + Verified.controlEdgeInset),
        )
        // weatherBadge — small white rounded box top-left: condition icon + temperature, AQI + dot below.
        WeatherBadge(
            weather,
            Modifier
                .align(Alignment.TopStart)
                .padding(start = Verified.controlEdgeInset, top = statusBarTop + Verified.controlEdgeInset)
                .graphicsLayer { alpha = 1f - cardProgress(); clip = alpha < 1f },
        )

        Layout(
            modifier = Modifier.align(Alignment.BottomCenter)
                .then(if (homeEnabled) Modifier else Modifier.clearAndSetSemantics {}),
            content = {
        HomeCardFrame(
            heightProvider = ::visibleHeight,
            progressProvider = ::cardProgress,
            small = small,
            medium = medium,
            shot = shot,
            headerMeasured = measuredHeaderHeightPx != null,
            enabled = homeEnabled,
            query = query,
            searching = searching,
            onClose = { if (homeEnabled) collapse() },
            bottomSafeOffset = bottomSafeOffset,
            onHeaderMeasured = { measuredHeaderHeightPx = it },
            // [C9b/B07] Direct drag, close wait and settle are distinct busy states; body scrolling is gated in HomeCard.
            pillReady = homeEnabled && !cardDragging && pendingClose == null && !cardState.isAnimationRunning &&
                cardState.targetValue == cardState.settledValue && cardState.settledValue != HomeCardDetent.Small,
            onQueryChange = {
                if (!homeEnabled) return@HomeCardFrame
                cancelPendingClose()
                // Editing the text after a search drops the old results/pins so suggestions show again.
                if (it != query) PlaceSearch.clear() // invalidate pending replies even before results are visible
                query = it
            },
            onSearchFocused = {
                if (!homeEnabled) return@HomeCardFrame
                cancelPendingClose()
                // also when already "searching" but the sheet was pushed down (user 2026-11-29: bar could not be reopened)
                if (!searching || cardState.targetValue != HomeCardDetent.Large) { searching = true; DiagLog.post("search focused"); settle(HomeCardDetent.Large) }
            },
            modifier = Modifier
                .then(if (homeEnabled) Modifier.nestedScroll(cardNestedScroll) else Modifier)
                .anchoredDraggable(
                    state = cardState,
                    enabled = homeEnabled,
                    interactionSource = cardInteractions,
                    orientation = Orientation.Vertical,
                    flingBehavior = cardFlingBehavior,
                ),
        )
            },
        ) { measurables, constraints ->
            val card = measurables.single().measure(constraints)
            layout(card.width, card.height) { if (homeEnabled) card.place(0, 0) }
        }

        // directionsPanel — full presentation survives logical close until AnimatedVisibility disposes exit.
        // Purpose/Contract: retain rows without delaying request cancellation; reopened sessions win disposal.
        // Invocation: Close/Back below. Visual: unchanged slide, populated content. Verification: syntax only.
        val directionsPresentation = Directions.presentation()
        BackHandler(enabled = Directions.place != null) { Directions.close() }
        AnimatedVisibility(
            visibleState = directionsVisibility,
            modifier = Modifier.align(Alignment.BottomCenter).zIndex(2f),
            enter = slideInVertically(tween(Provisional.detentAnimMs, easing = FastOutSlowInEasing)) { it },
            exit = slideOutVertically(tween(Provisional.detentAnimMs, easing = FastOutSlowInEasing)) { it },
            label = "directions",
        ) {
            DisposableEffect(Unit) { onDispose { Directions.releaseClosedPresentation() } }
            directionsPresentation?.let { p ->
                DirectionsPanel(
                    presentation = p,
                    interactive = directionsOpen,
                    modifier = Modifier.onGloballyPositioned {
                        directionsCoordinates[0] = it
                        if (directionsOpen && directionsVisibility.isIdle && directionsVisibility.currentState) onDirectionsBounds(it.boundsInWindow())
                    }.fillMaxWidth()
                        .padding(horizontal = ChromeGlass.panelInset)
                        .padding(bottom = ChromeGlass.panelInset + bottomSafeOffset)
                        .heightIn(max = maxHeight * 0.6f),
                )
            }
        }
        // lookAroundWindow — full-screen Look Around that grows out of the binoculars circle (LookAroundViewer.kt).
        Box(Modifier.fillMaxSize().zIndex(5f)) { LookAroundOverlay() }
        // placeCard — floating glass card, slides up from the bottom OVER the collapsed search bar; slides down on X.
        var lastPlace by remember { mutableStateOf<PlaceResult?>(null) }
        if (shownPlace != null) lastPlace = shownPlace
        val placeVisibility = remember { MutableTransitionState(false) }
        SideEffect { placeVisibility.targetState = shownPlace != null }
        AnimatedVisibility(
            visibleState = placeVisibility,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(tween(Provisional.detentAnimMs, easing = FastOutSlowInEasing)) { it },
            exit = slideOutVertically(tween(Provisional.detentAnimMs, easing = FastOutSlowInEasing)) { it },
            label = "placeCard",
        ) {
            lastPlace?.let { p ->
                PlaceCard(
                    place = p,
                    onClose = { if (!AirportCategoryReturn.tryReturn(p.id)) { DiagLog.post("place close"); collapse() } },
                    entryReady = homeEnabled && shownPlace != null && placeVisibility.isIdle && placeVisibility.currentState && placeVisibility.targetState,
                    // [C8a/B08] Total card budgets exclude the actual outer bottom insets once;
                    // PlaceCard subtracts its measured header and constrains the remaining body to zero or more.
                    mediumCardHeight = (medium.dp - ExtrasProvisional.floatingInset - bottomSafeOffset).coerceAtLeast(0.dp),
                    fullCardHeight = (large.dp - ExtrasProvisional.floatingInset - bottomSafeOffset).coerceAtLeast(0.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ExtrasProvisional.floatingInset)
                        .padding(bottom = ExtrasProvisional.floatingInset + bottomSafeOffset)
                        .graphicsLayer { alpha = if (AirportCategoryReturn.sheetOpen) 0f else 1f }
                        .onSizeChanged { placeCardPx = it.height },
                )
            }
        }

        // airportCategorySheet: "<Category> at JFK" list above the place card; taps outside it reach the map.
        AirportSheetHost.request?.let { (d, c) -> androidx.compose.runtime.key(d, c.label) { AirportCategorySheet(d, c) { AirportSheetHost.request = null } } }

        AnimatedVisibility(
            visible = modePickerOpen,
            modifier = Modifier.fillMaxSize(),
            enter = fadeIn(tween(Provisional.detentAnimMs, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(Provisional.detentAnimMs, easing = FastOutSlowInEasing)),
            label = "mapModesOverlay",
        ) {
            Box(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) { detectTapGestures { modePickerOpen = false } },
                )
                // mapModesPanel — floating glass panel inset from both sides and the bottom (not edge to edge).
                MapModesPanel(
                    selected = mapMode,
                    // Picking a mode keeps the panel open (recording: the blue ring moves, the panel stays).
                    onSelect = { DiagLog.post("map mode -> ${it.name}"); onMapModeSelected(it) },
                    traffic = trafficOn, onTraffic = { DiagLog.post("traffic -> $it"); onTrafficChange(it) },
                    labels = labelsOn, onLabels = { DiagLog.post("labels -> $it"); onLabelsChange(it) },
                    onClose = { modePickerOpen = false; DiagLog.post("map modes close") },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = ChromeGlass.panelInset)
                        .padding(bottom = ChromeGlass.panelInset + bottomSafeOffset)
                        .animateEnterExit(
                            enter = slideInVertically(
                                animationSpec = tween(Provisional.detentAnimMs, easing = FastOutSlowInEasing),
                                initialOffsetY = { it },
                            ),
                            exit = slideOutVertically(
                                animationSpec = tween(Provisional.detentAnimMs, easing = FastOutSlowInEasing),
                                targetOffsetY = { it },
                            ),
                        ),
                )
            }
        }
    }
}

/** floatingControlsStack — two 48-pt white circles stacked bottom-right above the card: map mode, then user location.
 * Contract: enabled is shared by both layouts and disables both leaf actions when the owner is hidden.
 * Invocation: MainScreen visibility threshold. Verification: source wiring only; runtime focus/touch pending. */
@Composable
private fun FloatingControls(
    mapMode: MapMode,
    locationState: LocationState,
    onMapModeTap: () -> Unit,
    onLocationTap: () -> Unit,
    modifier: Modifier,
    enabled: Boolean = true,
) {
    if (DevFlags.screenshotLayout) {
        // floatingControlsPill — screenshot layout: ONE tall white capsule, map mode on top, location below,
        // thin divider between (recording). Geometry not REA-traced.
        Column(
            modifier.glass(RoundedCornerShape(Decided.controlButton / 2), raised = 1f), // liquid-glass look (IosChrome), raised 3D look
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ControlButton(mapMode.icon, Verified.controlTint, onMapModeTap, "Map modes: ${mapMode.title}", Color.Transparent, enabled)
            Box(Modifier.width(ExtrasProvisional.pillDividerWidth).height(0.5.dp).background(ExtrasProvisional.dividerColor))
            ControlButton(locationState.icon, Verified.userLocationTint, onLocationTap, "Center on your location", Color.Transparent, enabled)
        }
        return
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(MapsUiSpacing.discreetListRowSpacingPoints.dp)) {
        ControlButton(mapMode.icon, Verified.controlTint, onMapModeTap, "Map modes: ${mapMode.title}", enabled = enabled)
        ControlButton(locationState.icon, Verified.userLocationTint, onLocationTap, "Center on your location", enabled = enabled)
    }
}

/** Purpose: name map-mode/location actions for accessibility in both existing control layouts.
 * Invocation: FloatingControls. Contract: one labelled parent button owns the action; crossfading images remain
 * decorative, so outgoing icons do not create duplicate announcements. Callback and dimensions are unchanged.
 * The owning group's enabled flag disables input when fully hidden, including keyboard activation.
 * Visual: original circular icon or capsule cell and 220 ms crossfade retained.
 * Verification: source/caller review; Android compilation and TalkBack/keyboard acceptance pending. */
@Composable
private fun ControlButton(icon: Int, tint: Color, onClick: () -> Unit, label: String, background: Color = Provisional.controlColor, enabled: Boolean = true) {
    Box(
        Modifier.size(Decided.controlButton).clip(CircleShape).background(background)
            .semantics { contentDescription = label }.clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        // Icon swaps (map mode, location state) crossfade instead of jumping (user 2026-11-30 "animate the icons").
        Crossfade(targetState = icon, animationSpec = tween(220), label = "controlIcon") { i ->
            Image(
                painterResource(i), contentDescription = null,
                modifier = Modifier.height(Verified.controlSymbolPoint),
                colorFilter = ColorFilter.tint(tint),
            )
        }
    }
}

/**
 * Purpose: isolate real per-frame sheet sizing/shape reads from MainScreen and its unrelated content.
 * Invocation: MainScreen passes live height/progress providers and unchanged data/action callbacks.
 * Contract: only this frame composes from moving geometry; content remains the existing HomeCard, with
 * real height/padding/corners, no scaling or duplicate body. Outer bottom spacing is consumed before the
 * body's keyboard padding, including during expansion. Input ownership stays on the supplied modifier.
 * Visual: same capsule-to-full-sheet shape, inset, grabber clearance, fill and safe-area interpolation.
 * Verification: exact formula/caller review and syntax checks; frame-time and rendered equivalence pending.
 */
@Composable
private fun HomeCardFrame(
    heightProvider: () -> Float,
    progressProvider: () -> Float,
    small: Float,
    medium: Float,
    shot: Boolean,
    headerMeasured: Boolean,
    enabled: Boolean,
    query: String,
    searching: Boolean,
    onClose: () -> Unit,
    bottomSafeOffset: Dp,
    onHeaderMeasured: (Int) -> Unit,
    pillReady: Boolean,
    onQueryChange: (String) -> Unit,
    onSearchFocused: () -> Unit,
    modifier: Modifier,
) {
    val visibleHeight = heightProvider()
    val progress = progressProvider()
    val floatInset = if (shot) ExtrasProvisional.floatingInset * (1f - progress) else 0.dp
    val navLift = if (shot) bottomSafeOffset * (1f - progress) else 0.dp
    val toMedium = if (medium > small) ((visibleHeight - small) / (medium - small)).coerceIn(0f, 1f) else 1f
    val topCorner = if (shot) lerp((small / 2f).dp, Decided.cardCorner, toMedium) else Decided.cardCorner
    val bottomCorner = if (shot) topCorner * (1f - progress) else 0.dp
    HomeCard(
        enabled = enabled, query = query, searching = searching, onClose = onClose,
        topCorner = topCorner, bottomCorner = bottomCorner,
        glassFill = if (shot) ChromeGlass.fill + (1f - ChromeGlass.fill) * progress else null,
        raised = if (shot) 1f - toMedium else 0f, // 3D look on the floating bar, fades as the sheet grows
        bottomSafeOffset = if (shot) bottomSafeOffset * progress else bottomSafeOffset,
        onHeaderMeasured = onHeaderMeasured, pillReady = pillReady,
        headroom = if (shot) (9f * toMedium).dp else 0.dp,
        // Never expose Recents while the initial header measurement is still establishing Small.
        showContent = headerMeasured && visibleHeight > small,
        onQueryChange = onQueryChange, onSearchFocused = onSearchFocused,
        modifier = Modifier.fillMaxWidth()
            .graphicsLayer { alpha = if (headerMeasured && !AirportCategoryReturn.sheetOpen) 1f else 0f }
            .padding(horizontal = Provisional.cardSideInset)
            .padding(start = floatInset, end = floatInset, bottom = floatInset + navLift)
            .consumeWindowInsets(PaddingValues(bottom = floatInset + navLift))
            .height(visibleHeight.dp)
            .then(modifier),
    )
}

/**
 * Purpose: homeCard keeps its measured search/profile header while its body changes visibility.
 * Invocation: HomeCardFrame supplies the card height, bottom safe offset and small-layout visibility.
 * Contract: report only the header's pixel height, excluding the safe offset; the parent adds that
 * offset once and consumes that padding before the body's imePadding, avoiding counting it again while
 * the keyboard is open. Preserve scroll position while the body is hidden. No navigation/data callbacks added.
 * MainScreen retains this composition but unplaces it while Directions occludes it; enabled=false
 * disables its search text/gesture entry, with parent-owned drag, nested-scroll and semantics gating.
 * Visual: white bottom card with existing top corners; search stays above the navigation area when
 * collapsed, with Places/Recents/Guides below it when expanded.
 * Verification: source/syntax checks only; app compilation and rendered layout remain unverified.
 */
@Composable
private fun HomeCard(
    enabled: Boolean,
    query: String,
    searching: Boolean,
    onClose: () -> Unit,
    topCorner: Dp,
    bottomCorner: Dp,
    glassFill: Float?, // null = opaque REA card; else glass body alpha
    raised: Float, // 0..1 raised 3D look (floating bar only)
    bottomSafeOffset: Dp,
    onHeaderMeasured: (Int) -> Unit,
    headroom: Dp,
    pillReady: Boolean,
    showContent: Boolean,
    onQueryChange: (String) -> Unit,
    onSearchFocused: () -> Unit,
    modifier: Modifier,
) {
    val place = if (DevFlags.placeInSheet) PlaceSearch.selectedPlace else null // in-sheet place card (previous build)
    val bodyStates = rememberSaveableStateHolder()
    val bodyKey = when {
        place != null -> "place:${place.id}"
        query.isNotBlank() -> "results"
        searching && DevFlags.screenshotLayout -> "suggestions"
        else -> "home"
    }
    val shape = RoundedCornerShape(topStart = topCorner, topEnd = topCorner, bottomStart = bottomCorner, bottomEnd = bottomCorner)
    Column(
        modifier
            .then(if (glassFill != null) Modifier.glass(shape, glassFill, raised) else Modifier.clip(shape).background(Provisional.cardColor))
            // A place has the iPhone card's light grey under its white tiles and runs to the bottom of the screen.
            .then(if (place != null) Modifier.background(sheetPanel.copy(alpha = (glassFill ?: 1f).coerceIn(0f, 1f))) else Modifier)
            .padding(bottom = if (place != null) 0.dp else bottomSafeOffset)
            .consumeWindowInsets(PaddingValues(bottom = if (place != null) 0.dp else bottomSafeOffset)),
    ) {
        Box {
            // headroom sits OUTSIDE the measured header, so the small detent (= header height) stays the thin bar.
            Column {
                Spacer(Modifier.height(headroom))
                Box(Modifier.onSizeChanged { onHeaderMeasured(it.height) }) {
                    // X stays while there is text/results, so a picked result can be cleared after the keyboard closes.
                    if (place != null) PlaceHeader(place, onClose = { if (enabled && !AirportCategoryReturn.tryReturn(place.id)) PlaceSearch.deselect() }) // share · name/category · X
                    else SearchHeader(query, searching || query.isNotEmpty(), onQueryChange, onSearchFocused, onClose, enabled)
                }
            }
            SheetGrabber(Modifier.align(Alignment.TopCenter)) // grab line on the top edge; gains clearance as headroom grows (HomeExtras)
        }
        // HomeListRootController section order: FeatureDiscovery, Suggestions, Favorites(Places), Recents,
        // Collections(Your Guides), CuratedCollections, Footer. FeatureDiscovery/Suggestions/CuratedCollections
        // need data or flags and are not shown on a fresh install here; Footer content is unresolved.
        // Purpose: keep independent body scroll positions without replacing the search/header owner.
        // Invocation: body kind/place changes. Contract: native SaveableStateHolder restores by stable
        // string key; scroll remains composed when collapsed. No whole-body crossfade or extra layout node.
        // Visual: returning to a body restores its scroll; pill still waits for that body's drag/fling.
        // Verification: API/source/syntax only; real switches/recreation and both card modes pending.
        bodyStates.SaveableStateProvider(bodyKey) {
        val scrollState = rememberScrollState()
        val actionsReady = enabled && pillReady && !scrollState.isScrollInProgress
        if (showContent) {
            Box(Modifier.fillMaxWidth().weight(1f).imePadding()) { // rows scroll clear of the keyboard (adjustResize, no pan)
            Column(Modifier.verticalScroll(scrollState)) {
                if (place != null) {
                    PlaceBody(place, PlaceSearch.userProvider()) // actions, Hours/rating/Distance, photos (IosChrome)
                } else if (query.isNotBlank()) {
                    SearchResultsList() // PlaceSearch: suggestions while typing, results after Search
                } else if (searching && DevFlags.screenshotLayout) {
                    SearchSuggestions(onPick = { onQueryChange(it); PlaceSearch.search(it) }) // HomeExtras: Recents + Find Nearby
                } else {
                    // Places card removed (user 2026-11-29: does not want it; iOS recording shows none).
                    FavouritesSection()
                    RecentsSection(onPick = { onSearchFocused(); onQueryChange(it); PlaceSearch.search(it) })
                    SectionTitle(Verified.guidesTitle, first = false)
                    CollectionsList()
                }
            }
            // placeActionPill — floating "+ ☆ …" glass capsule at the bottom of the in-sheet place card.
            // placeActionPill fades in AFTER the sheet finishes expanding (user 2026-11-30), fades out when it moves again.
            androidx.compose.animation.AnimatedVisibility( // FQ: inside Column the ColumnScope overload would win
                visible = place != null && actionsReady,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp + bottomSafeOffset),
                enter = fadeIn(tween(Provisional.detentAnimMs / 2)),
                exit = fadeOut(tween(Provisional.detentAnimMs / 4)),
                label = "placeActionPill",
            ) { PlaceActionPill(Modifier, place = place, enabled = actionsReady) }
            }
        }
        }
    }
}

/**
 * Purpose/Visual: H02–H05 search field with magnifier, Apple Maps placeholder and 44-point profile.
 * Invocation: HomeCard's fixed header; existing query/focus callbacks remain the only actions.
 * Contract: editable text and placeholder use MapsTypography's original font with existing sizes
 * and colors; the profile image and search icon retain their original asset bindings.
 * Avatar/X alone crossfade over 200 ms; only the current enabled accessory owns touch/semantics.
 * Verification: original font glyph masks and source syntax checked; Android/IME appearance open.
 */
@Composable
private fun SearchHeader(query: String, searching: Boolean, onQueryChange: (String) -> Unit, onSearchFocused: () -> Unit, onClose: () -> Unit, enabled: Boolean) {
    // Contract: enabled follows the home-card input owner; disabled text cannot focus/edit/submit,
    // and rekeying the tap handler cancels an in-flight field gesture. Appearance stays unchanged.
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (DevFlags.screenshotLayout) Modifier.padding(start = 6.dp, end = 6.dp, top = 5.dp, bottom = 5.dp) // bar: thin (36 field + 5+5 = 46 dp, user 2026-11-29 "thin enough"); grabber overlays the top edge, adds no height
                  else Modifier.padding(horizontal = MapsUiSpacing.cardHeaderHorizontalControlPaddingPoints.dp)
                      .padding(top = MapsUiSpacing.cardHeaderTopPaddingPoints.dp, bottom = Verified.headerVerticalInset)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .height(if (DevFlags.screenshotLayout) 36.dp else Provisional.searchFieldHeight)
                .clip(if (DevFlags.screenshotLayout) CircleShape else RoundedCornerShape(Verified.searchFieldCorner)) // capsule field (recording)
                .background(Provisional.searchFieldColor)
                // searchFieldBorder — the inner field's own recessed rim: darker top, light bottom (user 2026-12-01)
                .border(LiveTune.fieldBorderWidth.dp, Brush.verticalGradient(listOf(Color.Black.copy(alpha = LiveTune.fieldBorderTopAlpha), Color.White.copy(alpha = LiveTune.fieldBorderBottomAlpha))), if (DevFlags.screenshotLayout) CircleShape else RoundedCornerShape(Verified.searchFieldCorner))
                .padding(horizontal = if (DevFlags.screenshotLayout) 12.dp else 8.dp)
                // tap (not drag) on the field → onSearchFocused even when focus never left it
                .pointerInput(enabled) {
                    if (enabled) awaitEachGesture {
                        val down = awaitFirstDown(pass = PointerEventPass.Initial)
                        val up = waitForUpOrCancellation(pass = PointerEventPass.Initial)
                        if (up != null && (up.position - down.position).getDistance() < viewConfiguration.touchSlop) onSearchFocused()
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                painterResource(R.drawable.sf_magnifyingglass), contentDescription = null,
                modifier = Modifier.height(Provisional.magnifier),
                colorFilter = ColorFilter.tint(Verified.placeholderColor),
            )
            Spacer(Modifier.width(6.dp))
            BasicTextField(
                value = query,
                enabled = enabled,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = TextStyle(fontFamily = MapsTypography.family, color = Color.Black, fontSize = Provisional.placeholderSize),
                modifier = Modifier.weight(1f).onFocusChanged { if (it.isFocused) onSearchFocused() },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    if (enabled) {
                        DiagLog.post("search submit"); RecentSearches.add(context, query); PlaceSearch.search(query); focusManager.clearFocus()
                    }
                }),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            BasicText(
                                Verified.placeholder,
                                style = TextStyle(fontFamily = MapsTypography.family, color = Verified.placeholderColor, fontSize = Provisional.placeholderSize),
                            )
                        }
                        inner()
                    }
                },
            )
            Spacer(Modifier.width(6.dp))
            SearchMicButton(onText = onQueryChange) // searchFieldMic — grey microphone at the field's right end (HomeExtras)
        }
        Spacer(Modifier.width(Provisional.profileGap))
        // searchAccessoryFade — existing avatar and X share the right-hand slot; no body is duplicated.
        Crossfade(targetState = searching, animationSpec = tween(200, easing = FastOutSlowInEasing), label = "searchAccessory") { showClose ->
        val active = enabled && showClose == searching
        Box(Modifier.then(if (active) Modifier else Modifier.clearAndSetSemantics {})) {
        // A tap on the profile button opens AppSettingsDialog: installed build and the "Check for updates" switch (Updater.kt).
        var settingsOpen by remember { mutableStateOf(false) }
        if (settingsOpen) AppSettingsDialog { settingsOpen = false }
        if (showClose) SearchCloseButton(onClose, enabled = active) else Box(
            // avatarCircle — 40 circle at the bar's right end in the screenshot layout (44 REA button otherwise)
            Modifier.size(if (DevFlags.screenshotLayout) 36.dp else Verified.profileButton).clip(CircleShape)
                // Developer toggle: long-press the profile button to switch REA <-> screenshot layout.
                .pointerInput(active) { if (active) detectTapGestures(onLongPress = { DevFlags.toggle(context) }, onTap = { settingsOpen = true }) }
                .padding(Verified.profileContentInset),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painterResource(R.drawable.sf_person_crop_circle), contentDescription = null,
                modifier = Modifier.size(if (DevFlags.screenshotLayout) 30.dp else Verified.profileSymbol),
                colorFilter = ColorFilter.tint(Verified.systemGray),
            )
        }
        }
        }
    }
}

/**
 * Purpose/Visual: section heading in the original font's semibold variation at the existing15sp.
 * Invocation: Places, Recents and Your Guides; first/later spacing stays1/26 with bottom10 points.
 * Contract: presentation-only heading; MapsTypography selects the bundled family without changing
 * the source-derived margins or text. Verification: source/font checks only, no rendered comparison.
 */
@Composable
private fun SectionTitle(text: String, first: Boolean) {
    val textInset = (MapsUiSpacing.contentHorizontalPaddingPoints + MapsUiSpacing.sectionHeaderHorizontalPaddingPoints).dp
    BasicText(
        text,
        modifier = Modifier.padding(
            start = textInset,
            top = if (first) Verified.sectionFirstTopMargin else Verified.sectionLaterTopMargin,
            bottom = Verified.sectionBottomMargin,
        ),
        style = TextStyle(fontFamily = MapsTypography.family, color = Color.Black, fontSize = Verified.sectionTitleSize, fontWeight = FontWeight.SemiBold),
    )
}

/**
 * Purpose: H06 Places heading and H07/H08 row, including its always-present Add item.
 * Invocation: HomeCard's existing body; no Add action or data feature is attached.
 * Contract: reuse the original CoreGlyphs plus rendition (identifier1829, weight4, dimension2=1,
 * scale3; original-coreglyphs/previews/91681-plus.png), copied unchanged as sf_plus.png.
 * This prototype glyph binding is not proof of GEO addPinnedStyleAttributes' final rendering.
 * Visual: the existing circular Add tile now contains a centered blue plus above its Add label;
 * column geometry, material and symbol size retain their explicitly provisional values.
 * Verification: resource byte identity and source syntax checks; rendered fidelity remains open.
 */
@Composable
private fun PlacesSection() {
    SectionTitle(Verified.placesTitle, first = true)
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = MapsUiSpacing.contentHorizontalPaddingPoints.dp)
            .animateContentSize(tween(SwiftUiDefaultMotion.durationMs, easing = SwiftUiDefaultMotion.easing)),
    ) {
        val columns = Verified.pinnedColumnsBySize[Decided.pinnedColumnIndex]
        val tile = (maxWidth - Provisional.pinnedGap * (columns - 1)) / columns
        Column(Modifier.width(tile), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier.size(tile).clip(CircleShape).background(Provisional.addTileColor),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painterResource(R.drawable.sf_plus), contentDescription = null,
                    modifier = Modifier.size(Provisional.addSymbolSize),
                    colorFilter = ColorFilter.tint(Verified.userLocationTint),
                )
            }
            Spacer(Modifier.height(4.dp))
            BasicText(Verified.addTitle, style = TextStyle(fontFamily = MapsTypography.family, color = Color.Black, fontSize = Provisional.addTitleSize))
        }
    }
}

/**
 * Purpose/Visual: H09 Recents heading and Nothing Here Yet empty state in the recovered font.
 * Invocation: HomeCard body. Contract: keep existing strings, sizes and provisional visibility;
 * the title uses semibold and description regular. Nonempty history uses shared ID-aware More/Remove/Clear actions.
 * Verification: source/font checks only; original empty-state eligibility and device layout open.
 */
@Composable
private fun RecentsSection(onPick: (String) -> Unit) {
    SectionTitle(Verified.recentsTitle, first = true) // first section now that Places is gone
    // Saved searches/places (RecentSearches) — same rounded group as the search state (user 2026-11-29:
    // recents showed only after tapping the bar). Empty state only when nothing is saved yet.
    if (RecentSearches.items.isNotEmpty()) {
        Box(Modifier.padding(horizontal = MapsUiSpacing.contentHorizontalPaddingPoints.dp)) {
            RecentHistoryGroup(onPick)
        }
        return
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = MapsUiSpacing.textHorizontalPaddingPoints.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicText(Verified.recentsEmptyTitle, style = TextStyle(fontFamily = MapsTypography.family, color = Color.Black, fontSize = Provisional.emptyTitleSize, fontWeight = FontWeight.SemiBold))
        Spacer(Modifier.height(4.dp))
        BasicText(Verified.recentsEmptyBody, style = TextStyle(fontFamily = MapsTypography.family, color = Verified.systemGray, fontSize = Provisional.emptyBodySize))
    }
}

/** Purpose/Visual: nonempty Favourites list above Recents, showing saved names and addresses.
 * Invocation: home body; each row reopens the exact saved place ID through existing PlaceSearch.openPlaceId.
 * Contract: the persisted FavouritePlaces owner drives rows; duplicate display names never choose a different ID.
 * Verification: source/caller/syntax review; real navigation and restart persistence pending. */
@Composable
private fun FavouritesSection() {
    if (FavouritePlaces.items.isEmpty()) return
    SectionTitle("Favourites", first = true)
    Column(Modifier.fillMaxWidth().padding(horizontal = MapsUiSpacing.contentHorizontalPaddingPoints.dp)
        .clip(RoundedCornerShape(ChromeGlass.tileCorner)).background(Color.White)) {
        FavouritePlaces.items.forEach { place ->
            androidx.compose.runtime.key(place.id) {
            Column(Modifier.fillMaxWidth().clickable(role = Role.Button) { PlaceSearch.openPlaceId(place.id) }.padding(12.dp)) {
                BasicText(place.name, style = TextStyle(fontFamily = MapsTypography.family, fontSize = 17.sp, color = Color.Black))
                place.address?.let { BasicText(it, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = TextStyle(fontFamily = MapsTypography.family, fontSize = 13.sp, color = Verified.systemGray)) }
            }
            }
        }
    }
}
