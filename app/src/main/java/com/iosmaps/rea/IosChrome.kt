package com.iosmaps.rea

import androidx.compose.ui.composed
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.animation.core.animate
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.draw.clipToBounds
import android.content.Intent
import android.location.Location
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.AnchoredDraggableDefaults
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.roundToInt
import java.util.concurrent.Executors

/**
 * IosChrome — the iOS 26 floating chrome the user asked for on 2026-11-29 from the YouTube
 * recording ("How to view apple map in 3D", @NVGTechOfficial), screenshots in this session:
 *
 * - [glass]: the "liquid glass" material on every floating surface. LIMIT (researched 2026-11-29):
 *   real refraction (Kyant backdrop) must sample what is behind the glass, but Google's MapView draws
 *   into a SurfaceView, which no Compose/RenderNode layer can sample, and Google documents no
 *   TextureView mode (Mapbox and HERE have one; Google does not). So this is the glass LOOK only:
 *   translucent white body, a lit top sheen and a light-to-dark rim. No backdrop blur/refraction.
 * - [MapModesPanel]: floating panel, inset from both sides and the bottom (it does NOT run edge to
 *   edge), all four corners round, centred "Map Modes" title, X circle top-right, four square
 *   tiles with labels, selected tile ringed blue; dragging it up expands it to show the
 *   Traffic / Labels switches in a rounded group; dragging down collapses, then dismisses.
 * - Place card ([PlaceHeader], [PlaceBody], [PlaceActionPill]): share circle left, centred name +
 *   category, X circle right; three action buttons (Directions filled, Call, Website tinted);
 *   Hours / rating / Distance row; photo strip; floating "+ ☆ …" pill at the bottom. Scrolled down
 *   (card at its small height) only the header row shows.
 *
 * Value sources: strings from rea/strings_en.json where they exist ("Map Modes", "Directions",
 * "Call", "Website", "Hours", "Distance", "Explore", "Driving", "Transit", "Satellite").
 * "Traffic", "Labels", "Closed" are NOT in that file — taken from the recording. Every size,
 * colour and corner in [ChromeGlass] is read off the recording frames, not REA — fix-up queue.
 * Data: donor Apple place/search components; Coil lazily loads source photo URLs and attribution.
 * Photos open the animated fullscreen donor viewer; rich source fields follow below the strip.
 * Verification: live response and parser checks; Android UI remains unverified.
 */
internal object ChromeGlass {
    val fill = 0.80f                          // white body alpha over the map (recording: map faintly visible)
    // [C1] 2026-11-30 map blur OFF (user: "disable the blur for now because it's just making things worse").
    // false = panels are the plain translucent white body (fill alpha) + shadow, no GlassBackdrop snapshots at all;
    // MainActivity.snapshotGlassBackdrop/trackGlass return immediately. true = the old snapshot blur comes back unchanged.
    const val mapBlur = false
    val blurFill = 0.30f                      // white body alpha when the blurred map (GlassBackdrop) is drawn underneath
    const val blurFadeMs = 150                // blurred backdrop fade in/out (camera idle / moving)
    val rimTop = Color.White.copy(alpha = 0.95f)
    val rimBottom = Color.Black.copy(alpha = 0.10f)
    val rimWidth = 0.75.dp
    val panelCorner = 32.dp                   // Map Modes panel + place card (same as Decided.cardCorner)
    val panelInset = 8.dp                     // gap to the screen sides and bottom (recording)
    val circleButton = 44.dp                  // share / X circles
    val circleFill = Color(0x1F767680)
    val tileCorner = 12.dp
    val tileRing = 2.5.dp
    val tileGap = 10.dp
    val actionHeight = 53.dp                  // iPhone card, simulator 2026-12-05
    val actionCorner = 20.dp
    val blue = Color(0xFF0088FF)              // = Verified.userLocationTint
    val teal = Color(0xFF34C3D6)              // selected map-mode tile ring (recording)
    val blueTint = Color(0x260088FF)
    val green = Color(0xFF34C759)
    val red = Color(0xFFFF3B30)
    val gray = Color(0xFF8E8E93)
    val photoHeight = 175.dp                  // iPhone card: square pictures, 10 pt apart
    val photoCorner = 26.dp
    val pillHeight = 44.dp
    const val animMs = 250
    val modeDismissTravel = 24.dp // existing further-down dismissal distance, no longer an expand/collapse trigger
}

internal object ChromeText {
    const val mapModes = "Map Modes"          // [Map Mode Picker] Map Modes
    const val traffic = "Traffic"             // recording (not in strings_en.json)
    const val labels = "Labels"               // recording (not in strings_en.json)
    const val directions = "Directions"       // [Route Planning] Directions Title
    const val call = "Call"                   // Call
    const val website = "Website"             // Publishers_Website_Action_Row
    const val hours = "Hours"                 // Hours [Placecard]
    const val open = "Open"                   // Open [Ridesharing]
    const val closed = "Closed"               // recording counterpart of Open (not in strings_en.json)
    const val distance = "Distance"           // [Library Places] Distance
}

/** Liquid-glass look (see the LIMIT note above): translucent body + top sheen + lit rim. */
internal fun Modifier.glass(shape: Shape, fill: Float = ChromeGlass.fill, raised: Float = 0f): Modifier =
    // floatingShadow — every floating surface casts a soft shadow onto the map (user 2026-11-29)
    this.shadow(16.dp, shape, clip = false, ambientColor = Color.Black.copy(alpha = 0.22f), spotColor = Color.Black.copy(alpha = 0.38f)) // more visible (user 2026-11-30)
        .clip(shape)
        // [C1] blur off: plain translucent body (the pre-blur look). Flip ChromeGlass.mapBlur to bring the blur back.
        .then(if (ChromeGlass.mapBlur) Modifier.blurredMapBehind(fill) else Modifier.background(Color.White.copy(alpha = fill)))
        .then(
            if (DevFlags.liquidGlass) Modifier
                .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.35f), Color.Transparent)))
                .border(ChromeGlass.rimWidth, Brush.verticalGradient(listOf(ChromeGlass.rimTop, ChromeGlass.rimBottom)), shape)
            else Modifier, // plain transparent: just the translucent body + shadow
        )
        // raised (0..1): 3D look — top sheen, soft bottom shade, lit rim (user 2026-12-01). Values: LiveTune.raised*.
        .then(
            if (raised > 0f) Modifier
                .background(Brush.verticalGradient(0f to Color.White.copy(alpha = LiveTune.raisedSheenAlpha * raised), 0.55f to Color.Transparent, 1f to Color.Black.copy(alpha = LiveTune.raisedShadeAlpha * raised)))
                .border(LiveTune.raisedRimWidth.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = LiveTune.raisedRimTopAlpha * raised), Color.White.copy(alpha = LiveTune.raisedRimBottomAlpha * raised))), shape)
            else Modifier,
        )

/**
 * blurredMapBehind — frosted-glass body: this surface's own slice of the blurred map snapshot (GlassBackdrop) drawn
 * under a translucent white layer (ChromeGlass.blurFill when the blur is showing, else [fill]). Surfaces asked for a
 * near-opaque fill (e.g. Directions 0.97) keep that fill. Blur fades out while the camera moves.
 */
private fun Modifier.blurredMapBehind(fill: Float): Modifier = composed {
    var topLeft by remember { mutableStateOf(Offset.Zero) }
    val img = GlassBackdrop.image
    val show by animateFloatAsState(if (GlassBackdrop.shown && img != null) 1f else 0f, tween(ChromeGlass.blurFadeMs), label = "glassBlur")
    val bodyAlpha = if (fill == ChromeGlass.fill) fill + (ChromeGlass.blurFill - fill) * show else fill
    this.onGloballyPositioned { topLeft = it.boundsInWindow().topLeft }
        .drawBehind {
            if (img != null && show > 0f) {
                // screen point P (map-local) -> snapshot point S = c + (P - c - shift) / k  (follows pans + zoom)
                val d = GlassBackdrop.DOWNSCALE.toFloat(); val k = GlassBackdrop.zoomScale.coerceAtLeast(0.05f)
                val cx = img.width * d / 2f; val cy = img.height * d / 2f
                val px = topLeft.x - GlassBackdrop.mapOrigin.x; val py = topLeft.y - GlassBackdrop.mapOrigin.y
                val sxF = (cx + (px - cx - GlassBackdrop.shift.x) / k) / d; val syF = (cy + (py - cy - GlassBackdrop.shift.y) / k) / d
                val sw = (size.width / k / d).toInt().coerceIn(1, img.width)
                val sh = (size.height / k / d).toInt().coerceIn(1, img.height)
                val sx = sxF.toInt().coerceIn(0, img.width - sw)
                val sy = syF.toInt().coerceIn(0, img.height - sh)
                drawImage(img, IntOffset(sx, sy), IntSize(sw, sh), IntOffset.Zero, IntSize(size.width.toInt(), size.height.toInt()),
                    alpha = show, filterQuality = FilterQuality.Low)
            }
            drawRect(Color.White.copy(alpha = bodyAlpha))
        }
}

private val title17 = TextStyle(fontFamily = MapsTypography.family, color = Color.Black, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)

@Composable
internal fun CircleIconButton(icon: Int, description: String, onClick: () -> Unit, iconHeight: androidx.compose.ui.unit.Dp = 15.dp, size: androidx.compose.ui.unit.Dp = ChromeGlass.circleButton) {
    Box(
        // circleGlassButton — grey circle with a thin light ring (recording crops: share / X on the place card)
        Modifier.size(size)
            .shadow(6.dp, CircleShape, clip = false, ambientColor = Color.Black.copy(alpha = 0.20f), spotColor = Color.Black.copy(alpha = 0.32f)) // more visible (user 2026-11-30)
            .clip(CircleShape).background(ChromeGlass.circleFill)
            .border(1.dp, Color.White.copy(alpha = 0.7f), CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Image(painterResource(icon), contentDescription = description, modifier = Modifier.height(iconHeight), colorFilter = ColorFilter.tint(Color.Black.copy(alpha = 0.56f)))
    }
}

// ───────────────────────────── Map Modes ─────────────────────────────

/** Tile label as in the recording (UK build says "Public Transport" for Transit). */
private fun modeLabel(mode: MapMode) = if (mode == MapMode.Transit) "Public Transport" else mode.title

/**
 * mapModeThumb — drawn stand-ins for Apple's tile pictures (recording): blue map with white blocks and
 * a dark diagonal road (Explore), white road with an orange route (Driving), white transit curves
 * (Public Transport), pale aerial texture (Satellite).
 */
private fun DrawScope.drawMapThumb(mode: MapMode) {
    val w = size.width; val h = size.height
    if (mode == MapMode.Satellite) {
        drawRect(Color(0xFFEDE8DC))
        val r = java.util.Random(7)
        repeat(40) {
            drawCircle(Color(0xFF6B5E4A).copy(alpha = 0.2f + r.nextFloat() * 0.4f), radius = w * (0.01f + r.nextFloat() * 0.03f),
                center = Offset(w * r.nextFloat(), h * r.nextFloat()))
        }
        return
    }
    drawRect(Brush.linearGradient(listOf(Color(0xFF8CCBF2), Color(0xFF4A9FE0)), start = Offset.Zero, end = Offset(w, h)))
    listOf(0.58f to 0.14f, 0.74f to 0.34f, 0.18f to 0.64f).forEach { (x, y) ->
        drawRoundRect(Color.White.copy(alpha = 0.55f), topLeft = Offset(w * x, h * y), size = Size(w * 0.16f, h * 0.12f), cornerRadius = CornerRadius(w * 0.03f))
    }
    when (mode) {
        MapMode.Explore -> drawLine(Color(0xFF2C3E57), Offset(-w * 0.1f, h * 0.95f), Offset(w * 0.75f, -h * 0.1f), strokeWidth = w * 0.16f)
        MapMode.Driving -> {
            drawLine(Color.White, Offset(w * 0.12f, h * 1.1f), Offset(w * 0.68f, -h * 0.1f), strokeWidth = w * 0.16f)
            drawLine(Color(0xFFFF8A3D), Offset(w * 0.12f, h * 1.1f), Offset(w * 0.68f, -h * 0.1f), strokeWidth = w * 0.06f)
        }
        else -> {
            val stroke = Stroke(width = w * 0.05f)
            drawPath(Path().apply { moveTo(0f, h * 0.8f); quadraticTo(w * 0.5f, h * 0.4f, w, h * 0.12f) }, Color.White, style = stroke)
            drawPath(Path().apply { moveTo(w * 0.3f, h); quadraticTo(w * 0.42f, h * 0.45f, w * 0.92f, 0f) }, Color.White, style = stroke)
        }
    }
}

private enum class MapModesDetent { Collapsed, Expanded, Dismissed }

/**
 * Purpose: make Map Modes height follow the finger instead of toggling after a fixed drag threshold.
 * Invocation: vertical panel drag or grabber tap; Close and settled pull-down dismissal call onClose.
 * Contract: Foundation owns drag/fling interruption, with explicit tween. Layout measures header/footer
 * first and details once; measured anchors initialize before offset reads. Zero-room details omit Expanded.
 * Visual: unchanged tiles, title, switches, credit, padding and glass; details reveal continuously under clip.
 * The selected teal tile ring fades over 200 ms using explicit tween; tile size and selection callback are unchanged.
 * Accessibility: the four labelled tiles form one single-selection radio group; ring state and selected semantics
 * share the same selected argument. The drawn thumbnails are decorative. TalkBack interaction remains unverified.
 * Verification: Foundation contracts and source/syntax review; touch, fling, resize and dismissal pending.
 */
@Composable
internal fun MapModesPanel(
    selected: MapMode,
    onSelect: (MapMode) -> Unit,
    traffic: Boolean,
    onTraffic: (Boolean) -> Unit,
    labels: Boolean,
    onLabels: (Boolean) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier,
) {
    val scope = rememberCoroutineScope()
    val dismissPx = with(LocalDensity.current) { ChromeGlass.modeDismissTravel.toPx() }
    val state = remember {
        AnchoredDraggableState(MapModesDetent.Collapsed, DraggableAnchors { MapModesDetent.Collapsed at 0f })
    }
    val fling = AnchoredDraggableDefaults.flingBehavior(
        state = state,
        positionalThreshold = { distance -> if (distance <= dismissPx) distance else distance / 2f },
        animationSpec = tween(ChromeGlass.animMs, easing = FastOutSlowInEasing),
    )
    LaunchedEffect(state.settledValue) {
        if (state.settledValue == MapModesDetent.Dismissed) onClose()
    }
    Layout(
        modifier = modifier
            .offset { IntOffset(0, state.requireOffset().coerceAtLeast(0f).toInt()) }
            .glass(RoundedCornerShape(ChromeGlass.panelCorner), fill = 0.88f)
            .anchoredDraggable(state, Orientation.Vertical, flingBehavior = fling)
            .padding(16.dp),
        content = {
        Column {
        // mapModesGrabber — small grey capsule at the top; tap toggles the Traffic/Labels section
        Box(Modifier.fillMaxWidth().height(10.dp).clickable {
            val target = if (state.targetValue == MapModesDetent.Expanded) MapModesDetent.Collapsed else MapModesDetent.Expanded
            if (!state.anchors.positionOf(target).isNaN()) scope.launch {
                DiagLog.post("map modes grabber expanded=${target == MapModesDetent.Expanded}")
                state.animateTo(target, tween(ChromeGlass.animMs, easing = FastOutSlowInEasing))
            }
        }) {
            SheetGrabber(Modifier.align(Alignment.TopCenter).offset(y = (-10).dp))
        }
        Box(Modifier.fillMaxWidth()) {
            BasicText(ChromeText.mapModes, Modifier.align(Alignment.Center), style = title17)
            Box(Modifier.align(Alignment.CenterEnd)) { CircleIconButton(R.drawable.sf_xmark, "Close", onClose) }
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(ChromeGlass.tileGap)) {
            MapMode.entries.forEach { mode ->
                val on = mode == selected
                val ring by animateColorAsState(if (on) ChromeGlass.teal else Color.Transparent,
                    tween(200, easing = FastOutSlowInEasing), label = "mapModeRing")
                Column(Modifier.weight(1f).selectable(selected = on, role = Role.RadioButton) { onSelect(mode) }, horizontalAlignment = Alignment.CenterHorizontally) {
                    // mapModeTile — square picture, thin white rim; selected = teal outer ring (recording)
                    Box(
                        Modifier.fillMaxWidth().aspectRatio(1f)
                            .border(ChromeGlass.tileRing, ring, RoundedCornerShape(ChromeGlass.tileCorner + 3.dp))
                            .padding(3.dp)
                            .clip(RoundedCornerShape(ChromeGlass.tileCorner))
                            .drawBehind { drawMapThumb(mode) }
                            .border(1.5.dp, Color.White.copy(alpha = 0.9f), RoundedCornerShape(ChromeGlass.tileCorner)),
                    )
                    Spacer(Modifier.height(6.dp))
                    BasicText(modeLabel(mode), style = TextStyle(fontFamily = MapsTypography.family, color = Color.Black, fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center))
                }
            }
        }
        }
        Layout(modifier = Modifier.fillMaxWidth().clipToBounds(), content = {
            Column {
            Spacer(Modifier.height(16.dp))
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(ChromeGlass.tileCorner)).background(Color(0x14767680))) {
                SwitchRow(ChromeText.traffic, traffic, onTraffic)
                Box(Modifier.fillMaxWidth().padding(start = 16.dp).height(0.5.dp).background(Color(0x1F000000)))
                SwitchRow(ChromeText.labels, labels, onLabels)
            }
            }
        }) { measurables, constraints ->
            val details = measurables.single().measure(constraints.copy(minHeight = 0))
            val anchors = DraggableAnchors {
                MapModesDetent.Collapsed at 0f
                if (details.height > 0) MapModesDetent.Expanded at -details.height.toFloat()
                MapModesDetent.Dismissed at dismissPx
            }
            val target = if (details.height == 0 && state.targetValue == MapModesDetent.Expanded) MapModesDetent.Collapsed else state.targetValue
            state.updateAnchors(anchors, newTarget = target)
            val height = (-state.requireOffset()).toInt().coerceIn(0, details.height)
            layout(details.width, height) { if (height > 0) details.placeRelative(0, 0) }
        }
        Column {
        // mapDataCredit — small grey provider line; Apple's own map retains detailed attribution.
        Spacer(Modifier.height(12.dp))
        BasicText("Apple Maps · Data providers credited on the map", Modifier.fillMaxWidth(), style = TextStyle(fontFamily = MapsTypography.family, color = ChromeGlass.gray, fontSize = 11.sp, textAlign = TextAlign.Center))
        }
        },
    ) { measurables, constraints ->
        val loose = constraints.copy(minHeight = 0)
        val header = measurables[0].measure(loose)
        val footer = measurables[2].measure(loose.copy(maxHeight = (constraints.maxHeight - header.height).coerceAtLeast(0)))
        val details = measurables[1].measure(loose.copy(maxHeight = (constraints.maxHeight - header.height - footer.height).coerceAtLeast(0)))
        val height = (header.height + details.height + footer.height).coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(maxOf(header.width, details.width, footer.width), height) {
            header.placeRelative(0, 0)
            details.placeRelative(0, header.height)
            footer.placeRelative(0, header.height + details.height)
        }
    }
}

/** Purpose: expose the existing Traffic/Labels row as one labelled, checked accessibility switch.
 * Invocation: MapModesPanel and the profile button's AppSettingsDialog. Contract: Foundation toggleable owns input/state semantics and calls onChange once;
 * IosSwitch remains decorative, so it creates no second focus target or action.
 * Visual: existing 48 dp row, text and animated track/thumb unchanged.
 * Verification: source modifier/caller review; Android compilation and TalkBack interaction pending. */
@Composable
internal fun SwitchRow(title: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(48.dp).toggleable(value = on, role = Role.Switch, onValueChange = onChange).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(title, Modifier.weight(1f), style = TextStyle(fontFamily = MapsTypography.family, color = Color.Black, fontSize = 17.sp))
        IosSwitch(on)
    }
}

/** iOS-style switch, 51×31 track, 27 thumb; tween only (no physics). */
@Composable
private fun IosSwitch(on: Boolean) {
    val x by animateDpAsState(if (on) 22.dp else 2.dp, tween(200, easing = FastOutSlowInEasing), label = "switchThumb")
    val track by animateColorAsState(if (on) ChromeGlass.green else Color(0x29787880), tween(200, easing = FastOutSlowInEasing), label = "switchTrack")
    Box(Modifier.size(51.dp, 31.dp).clip(CircleShape).background(track)) {
        Box(Modifier.offset(x = x, y = 2.dp).size(27.dp).clip(CircleShape).background(Color.White))
    }
}

// ───────────────────────────── Place card ─────────────────────────────

/** Purpose: expose Apple's rich source object to the existing native card.
 * Contract: unavailable fields stay absent; attribution remains with the source content.
 * Invocation: PlaceDetailsStore. Verification: retained live response/parser checks. */
data class PlaceDetails(val source: com.example.applemaps.map.Place) {
    val phone get() = source.phone
    val website get() = source.website
    val openNow get() = source.open
    val rating get() = source.rating
    val ratingCount get() = source.ratingCount
}

enum class PlaceLoadState { Loading, Ready, Failed }

/**
 * Purpose: retain rich metadata without eagerly decoding every image into memory.
 * Invocation: PlaceBody and Retry. Contract: one worker/generation, stale results rejected;
 * Coil owns lazy thumbnail/fullscreen image loading with the existing VelaApp bounded cache.
 * Visual: loading/retry states remain in the card. Verification: source and syntax; device UI pending.
 */
object PlaceDetailsStore {
    private val main = Handler(Looper.getMainLooper())
    private var worker = Executors.newSingleThreadExecutor()
    @Volatile private var gen = 0
    var forId by mutableStateOf<String?>(null); private set
    var details by mutableStateOf<PlaceDetails?>(null); private set
    var state by mutableStateOf(PlaceLoadState.Loading); private set

    fun load(id: String, force: Boolean = false) {
        if (id == forId && (state == PlaceLoadState.Loading || (!force && state == PlaceLoadState.Ready))) return
        val g = ++gen
        worker.shutdownNow(); worker = Executors.newSingleThreadExecutor()
        forId = id; details = null; state = PlaceLoadState.Loading
        worker.execute {
            val value = PlaceSearch.fetchDetails(id, force)?.let(::PlaceDetails)
            main.post {
                if (g != gen || id != forId) return@post
                if (value != null) PlaceSearch.nameDropped(id, value.source)
                details = value; state = if (value == null) PlaceLoadState.Failed else PlaceLoadState.Ready
            }
        }
    }
}

/**
 * Purpose: convert a retained detent position to measured body pixels without writing size into composition.
 * Invocation: PlaceCard measure updates the two bounds; main-thread gestures read them afterward.
 * Contract: position 0/1/2 means header/medium/full, including coincident or zero-size bounds.
 * Verification: source boundary review; device resize/gesture acceptance pending.
 */
private class PlaceCardGeometry {
    var mediumPx = 0f
    var fullPx = 0f
    fun height(position: Float): Float = if (position <= 1f) mediumPx * position.coerceAtLeast(0f)
        else mediumPx + (fullPx - mediumPx) * (position - 1f).coerceAtMost(1f)
    fun position(height: Float): Float = when {
        height <= mediumPx && mediumPx > 0f -> height / mediumPx
        fullPx > mediumPx -> 1f + (height - mediumPx) / (fullPx - mediumPx)
        height > 0f -> 1f
        else -> 0f
    }
}

/**
 * placeCard — the whole floating place card (recording): glass, round corners (a capsule when collapsed),
 * grabber on top, [PlaceHeader]; expanded shows [PlaceBody] (scrolls) with the "+ ☆ …" pill floating at
 * its bottom. Drag the card down → header only ("this when scroll"); drag up → expanded again.
 */
@Composable
internal fun PlaceCard(
    place: PlaceResult,
    onClose: () -> Unit,
    entryReady: Boolean,
    mediumCardHeight: androidx.compose.ui.unit.Dp,
    fullCardHeight: androidx.compose.ui.unit.Dp,
    modifier: Modifier,
) {
    // Follows the finger (user 2026-11-29: "can only swipe"): body height tracks every drag delta on the header
    // and, via nested scroll, on the body; release settles to header-only / medium / full with a tween.
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    // [C8a/B08] Purpose: measure header then body in one Layout pass, without size-to-composition feedback.
    // Invocation: parent constraints and layout-phase detent reads. Contract: caller excludes outer bottom
    // insets once; each child is measured once. Detent position survives size changes; gestures read current
    // plain geometry. Visual: normal-size text/hitboxes, no forced body minimum or scaled content.
    // Verification: source/syntax only; small-window, large-text and live resize acceptance pending.
    val geometry = remember(place.id) { PlaceCardGeometry() }
    var bodyPosition by remember(place.id) { mutableFloatStateOf(1f) }
    var lastDy by remember { mutableFloatStateOf(0f) }
    var moved by remember { mutableStateOf(false) }
    var settleJob by remember { mutableStateOf<Job?>(null) }
    // [C9b/B07] Purpose: hold the action pill until entry, direct/nested dragging and settle all finish.
    // Contract: epoch protects the busy flag from cancelled older settles; ScrollState covers body fling.
    // Visual: existing pill fades in only at rest and loses click actions immediately on motion/exit.
    // Invocation: parent transition, header gestures and body scroll. Verification: syntax; real motion pending.
    var dragging by remember { mutableStateOf(false) }
    var settling by remember { mutableStateOf(false) }
    var settleEpoch by remember { mutableStateOf(0L) }
    val bodyStates = rememberSaveableStateHolder()
    val bodyExpanded by remember(place.id) { derivedStateOf { bodyPosition > 0f } }
    fun cancelSettle() {
        settleEpoch++
        settleJob?.cancel(); settleJob = null; settling = false
    }
    LaunchedEffect(place.id) {
        cancelSettle(); moved = false; dragging = false
    }
    fun dragBy(dy: Float): Float {
        cancelSettle(); lastDy = dy
        val old = geometry.height(bodyPosition)
        val next = (old - dy).coerceIn(0f, geometry.fullPx)
        if (next != old) { bodyPosition = geometry.position(next); moved = true }
        return old - next
    }
    fun settle() {
        val epoch = ++settleEpoch
        settleJob?.cancel()
        moved = false
        settling = true
        val stops = listOf(0f, geometry.mediumPx, geometry.fullPx)
        val bodyPx = geometry.height(bodyPosition)
        val target = (if (lastDy < 0f) stops.indexOfFirst { it >= bodyPx - 1f }.let { if (it < 0) 2 else it }
            else stops.indexOfLast { it <= bodyPx + 1f }.coerceAtLeast(0)).toFloat()
        DiagLog.post("place card settle body=${(geometry.height(target) / density.density).toInt()}dp")
        settleJob = scope.launch {
            try {
                animate(bodyPosition, target, animationSpec = tween(ChromeGlass.animMs, easing = FastOutSlowInEasing)) { v, _ -> bodyPosition = v }
            } finally {
                if (epoch == settleEpoch) { settling = false; settleJob = null }
            }
        }
    }
    val conn = remember(place.id) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
                if (source == NestedScrollSource.UserInput && available.y < 0f && geometry.height(bodyPosition) < geometry.fullPx) Offset(0f, dragBy(available.y)) else Offset.Zero
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
                if (source == NestedScrollSource.UserInput && available.y > 0f) Offset(0f, dragBy(available.y)) else Offset.Zero
            override suspend fun onPreFling(available: Velocity): Velocity =
                if (moved) { settle(); available } else Velocity.Zero
        }
    }
    Layout(modifier = modifier.heightIn(max = fullCardHeight).glass(RoundedCornerShape(36.dp)).background(sheetPanel), content = {
        Box(
            Modifier.fillMaxWidth().pointerInput(place.id) {
                detectVerticalDragGestures(
                    onDragStart = { dragging = true; cancelSettle() },
                    onDragEnd = { dragging = false; settle() },
                    onDragCancel = { dragging = false; settle() },
                ) { change, dy -> change.consume(); dragBy(dy) }
            },
        ) {
            PlaceHeader(place, onClose)
            SheetGrabber(Modifier.align(Alignment.TopCenter))
        }
        // Purpose: retain separate scroll positions for each visited place in this card owner.
        // Invocation: place-ID switch; native provider restores saved body state without a transition.
        // Contract: provider adds no layout node; body remains the second measured child, including at zero
        // height. Header/gesture owner unchanged. Visual: A→B→A restores A rather than inheriting B's scroll.
        // Verification: source/SDK contract/syntax; real switching/collapse/recreation acceptance pending.
        bodyStates.SaveableStateProvider(place.id) {
        val bodyScroll = rememberScrollState()
        val actionsReady = entryReady && bodyExpanded && !dragging && !moved && !settling && !bodyScroll.isScrollInProgress
        Box(Modifier.fillMaxWidth().clipToBounds().nestedScroll(conn)) {
            Column(Modifier.verticalScroll(bodyScroll)) { PlaceBody(place, PlaceSearch.userProvider()) }
            androidx.compose.animation.AnimatedVisibility(
                visible = actionsReady,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                enter = fadeIn(tween(ChromeGlass.animMs / 2)),
                exit = fadeOut(tween(ChromeGlass.animMs / 4)),
                label = "separatePlaceActionPill",
            ) { PlaceActionPill(Modifier, place = place, enabled = actionsReady) }
        }
        }
    }) { measurables, constraints ->
        val header = measurables[0].measure(constraints.copy(minHeight = 0))
        geometry.fullPx = (constraints.maxHeight - header.height).coerceAtLeast(0).toFloat()
        geometry.mediumPx = (mediumCardHeight.toPx() - header.height).coerceIn(0f, geometry.fullPx)
        val bodyHeight = geometry.height(bodyPosition).toInt().coerceIn(0, geometry.fullPx.toInt())
        val body = measurables[1].measure(constraints.copy(minHeight = bodyHeight, maxHeight = bodyHeight))
        val height = (header.height + body.height).coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(maxOf(header.width, body.width), height) {
            header.placeRelative(0, 0)
            if (bodyHeight > 0) body.placeRelative(0, header.height)
        }
    }
}

/** Header row: share circle · name/category · X circle. Also the whole card at its small height.
 * Contract: Share delegates to PlaceActions, the same chooser/text used by More. Existing visual geometry unchanged.
 * Verification: source delegation reviewed; real Android chooser acceptance pending. */
@Composable
internal fun PlaceHeader(place: PlaceResult, onClose: () -> Unit) {
    val context = LocalContext.current
    Row(
        Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 5.dp, bottom = 5.dp), // thin like the search bar (user 2026-11-29); grabber overlays the top edge
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircleIconButton(R.drawable.sf_square_and_arrow_up, "Share", {
            PlaceActions.share(context, place)
        }, iconHeight = 16.dp, size = 36.dp)
        Column(Modifier.weight(1f).padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            BasicText(place.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = title17)
            // "Ice Cream Shop · Bedford Stuyvesant, Brooklyn" once Apple's answer is there
            listOfNotNull(place.type, PlaceDetailsStore.details?.source.takeIf { PlaceDetailsStore.forId == place.id }?.locality?.takeIf { it.isNotBlank() }).joinToString(" · ").takeIf { it.isNotEmpty() }?.let {
                BasicText(it, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(fontFamily = MapsTypography.family, color = ChromeGlass.gray, fontSize = 13.sp, textAlign = TextAlign.Center))
            }
        }
        CircleIconButton(R.drawable.sf_xmark, "Close", { DiagLog.post("place close"); onClose() }, iconHeight = 13.dp, size = 36.dp)
    }
}

/** Purpose: source-backed actions, detail recovery, lazy photos and full rich Apple card sections.
 * Invocation: both native card layouts; userLocation supplies the existing distance display.
 * Contract: source photo order/attribution retained; Coil's bounded cache replaces eager bitmap retention.
 * Visual: horizontal thumbnail scrolling, tappable animated viewer, then vertically scrolling rich sections.
 * Verification: live parser and syntax checks; Android compilation and real UI remain pending. */
@Composable
internal fun PlaceBody(place: PlaceResult, userLocation: Pair<Double, Double>?) {
    val context = LocalContext.current
    LaunchedEffect(place.id) { PlaceDetailsStore.load(place.id) }
    val d = PlaceDetailsStore.details.takeIf { PlaceDetailsStore.forId == place.id }
    val detailState = if (PlaceDetailsStore.forId == place.id) PlaceDetailsStore.state else PlaceLoadState.Loading
    fun open(intent: Intent, what: String) = try {
        context.startActivity(intent); DiagLog.post("place $what")
    } catch (e: Exception) {
        DiagLog.post("place $what failed: ${e.javaClass.simpleName}")
        Toast.makeText(context, "No app can open this", Toast.LENGTH_SHORT).show()
    }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton(R.drawable.sf_car_fill, ChromeText.directions, primary = true, enabled = true, Modifier.weight(1f)) {
                // Native Directions first; GO opens the existing Vela guidance screen.
                DiagLog.post("place directions"); Directions.open(place)
            }
            ActionButton(R.drawable.sf_phone_fill, ChromeText.call, primary = false, enabled = d?.phone != null, Modifier.weight(1f)) {
                d?.phone?.let { open(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + it.filter { c -> c.isDigit() || c == '+' })), "call") }
            }
            ActionButton(R.drawable.sf_safari_fill, ChromeText.website, primary = false, enabled = d?.website != null, Modifier.weight(1f)) {
                d?.website?.let { open(Intent(Intent.ACTION_VIEW, Uri.parse(it)), "website") }
            }
            // Fourth button of a business, as on iPhone: Apple's order link (DoorDash, Uber Eats, ...).
            d?.source?.placeActions?.firstOrNull { it.kind == com.example.applemaps.map.PlaceActionKind.ORDER }?.let { order ->
                ActionButton(R.drawable.ic_takeoutbag_and_cup_and_straw_fill, "Order", primary = false, enabled = true, Modifier.weight(1f)) {
                    open(Intent(Intent.ACTION_VIEW, Uri.parse(order.url)), "order")
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        if (detailState == PlaceLoadState.Failed) {
            BasicText("Details couldn't load. Retry", Modifier.fillMaxWidth().clickable(role = Role.Button) { PlaceDetailsStore.load(place.id) }.padding(16.dp),
                style = TextStyle(fontFamily = MapsTypography.family, color = ChromeGlass.blue, fontSize = 15.sp))
        }
        // As on iPhone a cell without a value is left out; dashes only while the details load.
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            val loading = detailState == PlaceLoadState.Loading
            if (d?.openNow != null || loading) InfoCell(ChromeText.hours, when (d?.openNow) { true -> ChromeText.open; false -> ChromeText.closed; null -> "–" },
                when (d?.openNow) { true -> ChromeGlass.green; false -> ChromeGlass.red; null -> ChromeGlass.gray }, Modifier)
            val overall = d?.source?.ratingCategories?.firstOrNull()
            if (overall != null) InfoCell(overall.count?.let { if (it == 1) "1 Rating" else "$it Ratings" } ?: "Ratings", " ${(overall.score * 100).roundToInt()}%", Color.Black, Modifier) {
                InfoIcon(R.drawable.sheet_thumbsup, 14.dp)
            } else if (d?.rating != null || loading) {
                val ratingLabel = (d?.source?.ratingSource ?: "Rating") + (d?.ratingCount?.let { " (${compactCount(it)})" } ?: "")
                InfoCell(ratingLabel, d?.rating?.let { "★ " + String.format(Locale.US, "%.1f", it) } ?: "–", Color.Black, Modifier)
            }
            val pay = d?.source?.acceptsApplePay == true; val tap = d?.source?.acceptsContactless == true
            if (pay || tap) InfoCell("Accepts", "", Color.Black, Modifier) {
                if (pay) InfoIcon(R.drawable.gtk_applepay, 24.dp)
                if (tap) InfoIcon(R.drawable.gtk_nfcoval, 24.dp)
            }
            if (userLocation != null) InfoCell(ChromeText.distance, formatDistance(userLocation, place), Color.Black, Modifier)
        }
        Spacer(Modifier.height(20.dp))
        d?.source?.airportDetails?.let { AirportCategoryGrid(it) } // above the photos, as on iPhone
        val gallery = d?.source?.let(PlacePhotoGallery::photos).orEmpty()
        androidx.compose.foundation.lazy.LazyRow(
            Modifier.fillMaxWidth(), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(PlaceSheetTune.tileGapDp.dp),
        ) {
            items(gallery.size) { index ->
                val photo = gallery[index]
                var failed by remember(place.id, photo.url) { mutableStateOf(false) }
                var attempt by remember(place.id, photo.url) { androidx.compose.runtime.mutableIntStateOf(0) }
                Box(Modifier.height(ChromeGlass.photoHeight).width(ChromeGlass.photoHeight)
                    .clip(RoundedCornerShape(ChromeGlass.photoCorner)).background(Color(0x14767680))
                    .clickable(role = Role.Button) { PlacePhotoGallery.open(gallery, index) },
                    contentAlignment = Alignment.Center) {
                    key(photo.url, attempt) {
                        coil.compose.AsyncImage(
                            model = photo.url, contentDescription = "Open photo ${index + 1} of ${place.name}",
                            contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize(),
                            onSuccess = { failed = false }, onError = { failed = true },
                        )
                    }
                    if (failed) BasicText("Retry photo", Modifier.clickable { failed = false; attempt++ }.padding(12.dp),
                        style = TextStyle(fontFamily = MapsTypography.family, color = ChromeGlass.blue, fontSize = 13.sp))
                    else PhotoSourceBadge(d?.source?.photoAlbums?.firstNotNullOfOrNull { a -> a.photos.firstOrNull { it.url == photo.url }?.provider })
                }
            }
        }
        if (detailState == PlaceLoadState.Ready && gallery.isEmpty()) {
            BasicText("No photos available", Modifier.padding(16.dp),
                style = TextStyle(fontFamily = MapsTypography.family, color = ChromeGlass.gray, fontSize = 13.sp))
        }
        Spacer(Modifier.height(PlaceSheetTune.sectionGapDp.dp))
        d?.source?.let { ApplePlaceSections(it, onDirections = { DiagLog.post("place directions (address)"); Directions.open(place) }) }
        // room for the floating pill and, as the body runs to the bottom of the screen, for the navigation buttons
        Spacer(Modifier.height(ChromeGlass.pillHeight + 32.dp + androidx.compose.foundation.layout.WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()))
    }
}

@Composable
private fun ActionButton(icon: Int, label: String, primary: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val content = if (primary) Color.White else if (enabled) ChromeGlass.blue else Color(0xFFB0B0B5)
    Column(
        modifier.height(ChromeGlass.actionHeight).clip(RoundedCornerShape(ChromeGlass.actionCorner))
            .background(if (primary) ChromeGlass.blue else ChromeGlass.blueTint)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val a = 1f
        Image(painterResource(icon), contentDescription = null, modifier = Modifier.height(18.dp), colorFilter = ColorFilter.tint(content.copy(alpha = a)))
        Spacer(Modifier.height(4.dp))
        BasicText(label, style = TextStyle(fontFamily = MapsTypography.family, color = content.copy(alpha = a), fontSize = 13.sp, fontWeight = FontWeight.SemiBold))
    }
}

@Composable
private fun InfoIcon(icon: Int, width: androidx.compose.ui.unit.Dp) =
    Image(painterResource(icon), null, Modifier.height(20.dp).width(width), colorFilter = ColorFilter.tint(Color.Black))

@Composable
private fun InfoCell(caption: String, value: String, valueColor: Color, modifier: Modifier, icons: (@Composable () -> Unit)? = null) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        BasicText(caption, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(fontFamily = MapsTypography.family, color = ChromeGlass.gray, fontSize = 13.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center))
        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            icons?.invoke()
            if (value.isNotEmpty()) BasicText(value, style = TextStyle(fontFamily = MapsTypography.family, color = valueColor, fontSize = 17.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center))
        }
    }
}

/** Purpose/Visual: floating "+ ☆ …" capsule; Favourite toggles a filled blue star and persistent local record.
 * Invocation: both card modes pass their displayed place and readiness. Add opens collections; More opens real place actions.
 * Contract: ID-based FavouritePlaces owner; retain outgoing place for drawing, but disable actions after close.
 * Verification: source/caller/syntax review; real persistence/restart and UI acceptance pending. */
@Composable
internal fun PlaceActionPill(modifier: Modifier, place: PlaceResult?, enabled: Boolean = true) {
    val context = LocalContext.current
    var retainedPlace by remember { mutableStateOf(place) }
    SideEffect { if (place != null) retainedPlace = place }
    val shownPlace = place ?: retainedPlace
    val favourite = shownPlace?.let { FavouritePlaces.contains(it.id) } == true
    Row(modifier.height(ChromeGlass.pillHeight).glass(CircleShape, fill = 0.9f).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        listOf(R.drawable.sf_plus to "Add", (if (favourite) R.drawable.sf_star_fill else R.drawable.sf_star) to (if (favourite) "Remove favourite" else "Favourite"), R.drawable.sf_ellipsis to "More").forEach { (icon, what) ->
            Box(
                Modifier.size(ChromeGlass.pillHeight).clip(CircleShape).clickable(enabled = enabled && place != null) {
                    if (what == "Favourite" || what == "Remove favourite") place?.let { FavouritePlaces.toggle(context, it) }
                    else if (what == "Add") place?.let(PlaceCollections::beginAdd)
                    else if (what == "More") place?.let(PlaceActions::open)
                },
                contentAlignment = Alignment.Center,
            ) {
                Image(painterResource(icon), contentDescription = what, modifier = Modifier.height(if (icon == R.drawable.sf_ellipsis) 4.dp else 18.dp),
                    colorFilter = ColorFilter.tint(if (icon == R.drawable.sf_star_fill) ChromeGlass.blue else Color.Black.copy(alpha = 0.7f)))
            }
        }
    }
}

private fun compactCount(n: Int): String = when {
    n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1_000_000.0)
    n >= 1_000 -> String.format(Locale.US, "%.1fK", n / 1_000.0)
    else -> n.toString()
}

/** Purpose: format place distance with the same unit/rounding policy as Directions.
 * Invocation: PlaceBody distance cell. Contract: existing Android geodesic calculation returns meters;
 * DistanceUnits owns conversion and locale formatting. No location-service lookup.
 * Visual: existing distance cell, localized numbers. Verification: source/syntax; device UI pending. */
private fun formatDistance(from: Pair<Double, Double>, to: PlaceResult): String {
    val r = FloatArray(1)
    Location.distanceBetween(from.first, from.second, to.lat, to.lon, r)
    return DistanceUnits.format(r[0].toDouble())
}
