package app.vela.ui.nav

import androidx.compose.ui.graphics.Color

/**
 * The guidance skin: one fixed palette for every navigation surface (maneuver banner,
 * lane band, ETA bar accents, arrival card) so active guidance reads as one designed
 * mode — the Google-immersive dark green-teal banner over the light SheetPalette bars —
 * instead of wallpaper-tinted Material surfaces. Deliberately FIXED like [app.vela.ui.SheetPalette]
 * (not Material-You tokens): a dynamic-color wallpaper must never wash out the banner
 * contrast at driving glance distance. Night variants pair with [app.vela.ui.theme.isAppInDarkTheme].
 */
object NavTheme {
    /** Instruction banner — matched to Google Maps' nav banner teal (sampled from a real
     *  Maps nav screenshot 2026-09-22: flat fill ≈ #1F6669–#2D7B7D). Night = same hue, deeper. */
    val BannerDay = Color(0xFF206C6E)
    val BannerNight = Color(0xFF17585B)

    /** Content on the banner: white primary, softened teal-white secondary. */
    val OnBanner = Color(0xFFFFFFFF)
    val OnBannerDim = Color(0xFFCFE0DE)

    /** Step-preview (swiped-ahead) banner: neutral grey so live vs preview is unmistakable. */
    val PreviewDay = Color(0xFFE8EAED)
    val PreviewNight = Color(0xFF3C4043)
    val OnPreviewDay = Color(0xFF202124)
    val OnPreviewNight = Color(0xFFE8EAED)

    /** End-navigation accent (Google's exit red), used as a tinted pill: 14% container, full-strength label. */
    val ExitRed = Color(0xFFEA4335)

    fun banner(dark: Boolean) = if (dark) BannerNight else BannerDay
    fun previewCard(dark: Boolean) = if (dark) PreviewNight else PreviewDay
    fun onPreviewCard(dark: Boolean) = if (dark) OnPreviewNight else OnPreviewDay
}
