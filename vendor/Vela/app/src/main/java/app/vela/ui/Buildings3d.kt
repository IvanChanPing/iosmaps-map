package app.vela.ui

import android.content.Context
import androidx.compose.runtime.mutableStateOf

/**
 * Whether the basemap's `building-3d` fill-extrusion layer renders (z16+). Extrusion is
 * the most fragment-shader-expensive thing the map draws, so this is the one-tap lever
 * for "panning stutters when zoomed in" on weaker GPUs. ON by default; the flat
 * footprints (a separate fill layer) always stay.
 */
object Buildings3d {
    val on = mutableStateOf(true)

    fun init(context: Context) {
        on.value = prefs(context).getBoolean(KEY, true)
        NavigationBuildings3d.init(context)
    }

    fun set(context: Context, value: Boolean) {
        on.value = value
        prefs(context).edit().putBoolean(KEY, value).apply()
    }

    private fun prefs(c: Context) = c.getSharedPreferences("vela_settings", Context.MODE_PRIVATE)
    private const val KEY = "buildings_3d"
}

/**
 * Purpose: persistent policy for 3D building extrusions while turn-by-turn navigation owns the map.
 * Invocation: Map settings → 3D buildings during navigation → Auto / Always / Off.
 * Contract: Auto shows extrusions below 30 mph or within the final half-mile; Always and Off are
 * explicit overrides. Satellite mode still suppresses extrusions, and the existing [Buildings3d]
 * switch continues to own ordinary browse-map rendering.
 * Verification: source/static review only as of 2026-09-22 16:56; Android runtime is unverified.
 * Visual: a three-chip selector directly below the existing 3D-buildings toggle in Map settings.
 */
enum class NavigationBuildingsMode { AUTO, ALWAYS, OFF }

object NavigationBuildings3d {
    val mode = mutableStateOf(NavigationBuildingsMode.AUTO)

    fun init(context: Context) {
        mode.value = runCatching {
            NavigationBuildingsMode.valueOf(prefs(context).getString(KEY, null) ?: NavigationBuildingsMode.AUTO.name)
        }.getOrDefault(NavigationBuildingsMode.AUTO)
    }

    fun set(context: Context, value: NavigationBuildingsMode) {
        mode.value = value
        prefs(context).edit().putString(KEY, value.name).apply()
    }

    private fun prefs(c: Context) = c.getSharedPreferences("vela_settings", Context.MODE_PRIVATE)
    private const val KEY = "navigation_buildings_3d_mode"
}
