package com.example.applemaps.map

import android.net.Uri
import android.webkit.WebResourceResponse
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Purpose: let satellite/hybrid request the higher-zoom images that Apple's existing endpoint serves.
 * Invocation: ConsumerMapController's GET bootstrap interception on a WebView network thread.
 * Contract: change only the two raster source maxima; preserve URLs, credentials, expiry and other data.
 * No token-bearing response is cached or logged. A failed fetch/parse leaves normal WebView loading intact.
 * Visual: pinch closer in satellite and hybrid; imagery may be magnified rather than contain extra detail.
 * Verification: live bootstrap/tiles19..24 and real browser pinch/render; GitHub compile and phone UI separate.
 */
internal object SatelliteZoomConfiguration {
    fun matches(uri: Uri): Boolean = uri.host == "cdn.apple-mapkit.com" && uri.path == "/ma/bootstrap"

    fun response(url: String, requestHeaders: Map<String, String>): WebResourceResponse? {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            // Same network bounds as the existing renderer-script interceptor; no UI-thread I/O.
            connection.connectTimeout = 10_000
            connection.readTimeout = 20_000
            requestHeaders.forEach { (key, value) ->
                if (!key.equals("Accept-Encoding", true)) connection.setRequestProperty(key, value)
            }
            if (connection.responseCode != 200) return null
            val body = JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            val sources = body.getJSONArray("tileSources")
            for (index in 0 until sources.length()) {
                val source = sources.getJSONObject(index)
                if (source.optString("tileSource") in setOf("satellite", "hybrid-overlay")) {
                    source.put("maxZoomLevel", maxOf(24, source.getInt("maxZoomLevel")))
                }
            }
            val headers = connection.headerFields.filterKeys { key ->
                key != null && !key.equals("Content-Length", true) && !key.equals("Content-Encoding", true) &&
                    !key.equals("Transfer-Encoding", true) && !key.equals("Connection", true) &&
                    !key.equals("Cache-Control", true)
            }.mapValues { (_, values) -> values.joinToString(", ") }.toMutableMap()
            headers["Cache-Control"] = "no-store"
            WebResourceResponse("application/json", "UTF-8", 200, "OK", headers,
                ByteArrayInputStream(body.toString().toByteArray(Charsets.UTF_8)))
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }
}
