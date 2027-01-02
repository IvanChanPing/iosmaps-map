package com.iosmaps.rea

/**
 * LiveTune — the 2D/3D button's settings, held in the app (user 2026-11-30: "I wanted to flip the settings",
 * no server). Tapping the 2D/3D glass circle (MapChrome.PitchButton → MainActivity.onPitchTap → applyPitch)
 * flips the view at once using these values; nothing is fetched or polled.
 *  - pitchTiltDeg — camera tilt for "3D" (Google Maps-style tilted flat map; 2D = 0).
 *  - pitchMinZoom — "3D" also zooms in to at least this level; 0 = never change the zoom.
 *  - pitchAnimMs  — length of the tilt animation (0 = jump).
 *  - buildings3d  — Google's raised 3D building blocks on/off (false = flat footprints only, like Google Maps).
 * Each tap logs "pitch tap ..." to DiagLog (imelog/iosmaps-map). Changing a value here needs one rebuild.
 */
object LiveTune {
    var pitchTiltDeg = 45f
    var pitchMinZoom = 0f
    var pitchAnimMs = 400
    var buildings3d = false

    // Raised 3D glass (user 2026-12-01 iOS screenshot): search bar, 2D/3D, binoculars and right pill get a top sheen,
    // a soft bottom shade and a lit rim; the inner search field gets its own recessed border. One rebuild per change.
    var raisedSheenAlpha = 0.45f      // white sheen at the top edge, fading out by 55% height
    var raisedShadeAlpha = 0.05f      // black shade at the bottom edge
    var raisedRimWidth = 1.0f         // dp, lit rim
    var raisedRimTopAlpha = 0.95f     // rim brightness at the top
    var raisedRimBottomAlpha = 0.35f  // rim brightness at the bottom
    var fieldBorderWidth = 0.75f      // dp, inner search field border
    var fieldBorderTopAlpha = 0.10f   // black at the field's top edge (recessed)
    var fieldBorderBottomAlpha = 0.90f // white at the field's bottom edge (light catch)

    // Place card Hours/Address/About/Reviews look (user 2026-12-01: match applemaps-consumer-nav's LOOK). One rebuild per change.
    var platterCorner = 16f           // dp, platter + review card corners
    var platterPad = 20f              // dp, padding inside a platter
    var platterAlpha = 1.0f           // platter white fill alpha (card body itself is 0.80 white)
    var platterTitleSize = 24f        // sp, bold "About" / "Ratings & Reviews"
    var platterLabelSize = 14f        // sp, grey "Hours" / "Address" labels and day names
    var platterBodySize = 17f         // sp, platter text
    var platterHoursSize = 15f        // sp, weekly hours times
    var platterAmPmSize = 13f         // sp, smaller AM/PM
    var platterDayWidth = 90f         // dp, day-name column
    var platterAboutLines = 5         // About lines before "More"
    var platterAboutLineHeight = 22f  // sp
    var platterCreditSize = 15f       // sp, "More on …"
    var reviewCardWidth = 240f        // dp
    var reviewCardHeight = 158f       // dp
    var reviewTextSize = 15f          // sp
    var reviewStarSize = 12f          // sp

    // Airport card icons (AirportCategoryGrid) and "<Category> at JFK" list (AirportCategorySheet), measured on the iOS simulator.
    var airportGridCircleDp = 40f; var airportGridRowPitchDp = 71f; var airportGridSidePadDp = 15f
    var airportGridLabelSize = 13f; var airportGridLabelGapDp = 6f
    var airportSheetTitleSize = 22f; var airportSheetTopCornerDp = 38f; var airportSheetCornerDp = 54f; var airportSheetInsetDp = 8f
    var airportRowPitchDp = 100f; var airportThumbDp = 64f; var airportRowNameSize = 17f; var airportRowSubSize = 15f
    var airportIndexMinRows = 20      // longer lists get the A-Z index
    var airportPlaceZoom = 18f        // map zoom for a place opened from an airport list
}
