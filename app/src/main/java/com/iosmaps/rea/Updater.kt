package com.iosmaps.rea

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import com.example.applemaps.VelaNavigationActivity
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/** Own FileProvider class (authority <applicationId>.updates), so it cannot clash with Vela's provider. */
class UpdateFileProvider : FileProvider()

/**
 * Updater — "Check for updates" (owner 2026-12-28: "Add it to web"); port of iosmaps-core's Updater.kt.
 *  - Each time the app comes to the front (MainActivity.onStart, at most once per 30 min) it asks GitHub for the newest
 *    release of IvanChanPing/iosmaps-map (public, no key).
 *  - The build knows its own number (BuildConfig.BUILD_NUMBER = the N of the release tag "ci-N-attempt", set by
 *    build-apk.yml). A higher N shows [UpdateDialog] with the notes of every release since this build.
 *    Not shown while the Vela navigation screen is open (VelaNavigationActivity.isOpen).
 *  - Update downloads iosmaps-apple-web-release.apk (same signing key) to cache/updates, checks size and SHA-256 against
 *    the release, then opens Android's installer. If "Install unknown apps" is off, that setting opens first and the
 *    install continues when the user comes back. If the app is in the background or navigating when the download ends,
 *    the pop-up stays and Update then installs the finished file at once.
 *  - Builds that are not releases (BUILD_NUMBER 0) never check. Off switch: profile button > "Check for updates".
 * State is main-thread only.
 */
object Updater {
    private const val RELEASES = "https://api.github.com/repos/IvanChanPing/iosmaps-map/releases"
    private const val APK = "iosmaps-apple-web-release.apk"
    private const val PREFS = "updates"
    private const val KEY = "check"
    private const val EVERY_MS = 30 * 60_000L

    internal class Offer(val build: Int, val url: String, val size: Long, val sha256: String?, val notes: String)

    internal var offer by mutableStateOf<Offer?>(null); private set
    /** Download progress 0..100, or null when nothing is downloading. */
    internal var progress by mutableStateOf<Int?>(null); private set
    var enabled by mutableStateOf(true); private set

    private val main = Handler(Looper.getMainLooper())
    private var lastCheck = 0L
    private var checking = false
    private var checkGeneration = 0
    @Volatile private var retryAt = 0L
    private var host = WeakReference<MainActivity>(null)
    @Volatile private var pending: File? = null
    @Volatile private var installing: File? = null
    private val filesLock = Any()
    /** The running download; each one has its own flag, so Cancel followed by Update can never revive the old one. */
    private class Job { @Volatile var cancelled = false }
    @Volatile private var job: Job? = null

    fun setEnabled(ctx: Context, on: Boolean) {
        enabled = on
        ++checkGeneration; checking = false
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        if (!on && progress == null) offer = null
        if (on) { lastCheck = 0L; host.get()?.let(::onOpen) }
    }

    /** Called every time the app comes to the front (MainActivity.onStart). */
    fun onOpen(a: MainActivity) {
        host = WeakReference(a)
        val app = a.applicationContext
        enabled = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, true)
        // Back from Android's "Install unknown apps" page: continue if it was allowed, otherwise let go of the install.
        pending?.let { f -> pending = null; if (a.packageManager.canRequestPackageInstalls()) install(a, f) }
        if (BuildConfig.BUILD_NUMBER <= 0) return
        cleanup(app, 0) // installed files also expire when checks are off
        val now = SystemClock.elapsedRealtime()
        if (!enabled || now < retryAt || !SmallIssues.expired(lastCheck, now, EVERY_MS, checking)) return
        checking = true
        val generation = ++checkGeneration
        thread(name = "update-check", isDaemon = true) {
            val result = runCatching { latest() }
            main.post {
                if (!SmallIssues.current(generation, checkGeneration)) return@post
                checking = false
                result.onSuccess { found ->
                    lastCheck = SystemClock.elapsedRealtime()
                    if (enabled && progress == null && pending == null && installing == null) offer = found
                    cleanup(app, found?.build ?: 0)
                }.onFailure { DiagLog.post("update check failed $it") } // tried again the next time the app opens
            }
        }
    }

    /** Deletes downloads that are installed or superseded, never one that is in use. */
    private fun cleanup(ctx: Context, retained: Int) {
        thread(name = "update-clean", isDaemon = true) { synchronized(filesLock) {
            File(ctx.cacheDir, PREFS).listFiles()?.forEach { f ->
                val n = Regex("^build-(\\d+)(?:-\\d+)?\\.(?:apk|part)$").find(f.name)?.groupValues?.get(1)?.toIntOrNull()
                if (n != null && SmallIssues.reclaim(n, BuildConfig.BUILD_NUMBER, retained,
                        job != null || pending != null || installing != null)) f.delete()
            }
        } }
    }

    internal fun installerReturned(ctx: Context) {
        synchronized(filesLock) { installing = null }
        cleanup(ctx.applicationContext, 0)
    }

    private fun buildOf(release: JSONObject) =
        Regex("^ci-(\\d+)-").find(release.optString("tag_name"))?.groupValues?.get(1)?.toIntOrNull()

    /** Blocking: the newest release if it is newer than this build. Reply shape read from the live API 2026-12-28. */
    private fun latest(): Offer? {
        val c = open("$RELEASES/latest")
        try {
            requireOk(c)
            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val n = buildOf(j)
            if (n == null || n <= BuildConfig.BUILD_NUMBER) return null
            val assets = j.optJSONArray("assets")
            val apk = (0 until (assets?.length() ?: 0)).mapNotNull { assets?.optJSONObject(it) }.firstOrNull { it.optString("name") == APK }
                ?: throw IOException("release $n has no $APK yet")
            return Offer(n, apk.getString("browser_download_url"), apk.optLong("size"),
                apk.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"),
                changesSince(BuildConfig.BUILD_NUMBER, n).joinToString("\n\n").ifBlank { "A new version of Maps Web is ready." })
        } finally { c.disconnect() }
    }

    /** Release notes: a "## What's new" heading, then one change per line ("- text"; older releases have plain text). */
    private fun changes(release: JSONObject) = release.optString("body").lines().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }.map { "• " + it.removePrefix("- ") }

    /** Blocking: the changes of every release after build [mine] up to [newest], newest first. */
    private fun changesSince(mine: Int, newest: Int): List<String> {
        val found = sortedMapOf<Int, List<String>>(reverseOrder())
        var next: String? = "$RELEASES?per_page=100" // GitHub's documented maximum; follow the server's continuation
        val visited = HashSet<String>()
        while (next != null) {
            check(visited.add(next)) { "release pagination loop" }
            val c = open(next)
            val list = try {
                requireOk(c)
                val result = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
                next = c.getHeaderField("Link")?.split(',')?.firstNotNullOfOrNull { part ->
                    Regex("<([^>]+)>;\\s*rel=\"next\"").find(part)?.groupValues?.get(1)
                }
                result
            } finally { c.disconnect() }
            for (r in (0 until list.length()).mapNotNull { list.optJSONObject(it) }) {
                val n = buildOf(r) ?: continue
                if (n in mine + 1..newest) found[n] = changes(r)
            }
        }
        check(found.containsKey(newest)) { "latest release missing from change history" }
        return found.values.flatten().distinct()
    }

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000; readTimeout = 30_000
        setRequestProperty("User-Agent", "Maps-Web"); setRequestProperty("Accept", "*/*")
    }

    /** HTTP failures leave the 30-minute pause untouched; GitHub's rate-limit headers decide the next try. */
    private fun requireOk(c: HttpURLConnection) {
        if (c.responseCode == 200) return
        if (c.responseCode == 403 || c.responseCode == 429) {
            retryAt = SmallIssues.retryDeadline(SystemClock.elapsedRealtime(), System.currentTimeMillis(),
                c.getHeaderField("Retry-After")?.toDoubleOrNull(), c.getHeaderField("X-RateLimit-Reset")?.toDoubleOrNull(),
                c.getHeaderField("X-RateLimit-Remaining")?.toDoubleOrNull())
        }
        throw IOException("http ${c.responseCode}")
    }

    internal fun dismiss() { synchronized(filesLock) { job?.cancelled = true; job = null }; offer = null; progress = null }

    internal fun download(ctx: Context, o: Offer) {
        if (progress != null || pending != null || installing != null) return
        val app = ctx.applicationContext
        val me = Job(); synchronized(filesLock) { job = me }; progress = 0
        thread(name = "update-download", isDaemon = true) {
            val folder = File(app.cacheDir, PREFS).apply { mkdirs() }
            val completed = File(folder, "build-${o.build}.apk")
            val file = File(folder, "build-${o.build}-${System.nanoTime()}.part")
            try {
                // A finished, checked file is used again (install put off, or the app restarted in between).
                if (!(completed.isFile && valid(completed, o))) {
                    val sha = MessageDigest.getInstance("SHA-256")
                    var done = 0L; var shown = 0
                    val c = open(o.url)   // GitHub redirects https -> https (followed)
                    try {
                        if (c.responseCode != 200) throw IOException("http ${c.responseCode}")
                        c.inputStream.use { input -> file.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (me.cancelled) throw IOException("cancelled")
                                val n = input.read(buf); if (n < 0) break
                                out.write(buf, 0, n); sha.update(buf, 0, n); done += n
                                val pct = if (o.size > 0) (done * 100 / o.size).toInt().coerceIn(0, 100) else 0
                                if (pct != shown) { shown = pct; main.post { if (!me.cancelled && job === me) progress = pct } }
                            }
                        } }
                    } finally { c.disconnect() }
                    if (o.size > 0 && done != o.size) throw IOException("size $done of ${o.size}")
                    if (o.sha256 != null && !hex(sha).equals(o.sha256, ignoreCase = true)) throw IOException("checksum differs")
                    synchronized(filesLock) {
                        if (me.cancelled || job !== me) throw IOException("cancelled")
                        if (!file.renameTo(completed)) throw IOException("couldn't keep the downloaded APK")
                    }
                }
                main.post {
                    if (me.cancelled || job !== me) return@post
                    progress = null
                    val a = host.get()
                    // In the background or navigating: the pop-up stays, and Update then installs this file at once.
                    if (a != null && a.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !VelaNavigationActivity.isOpen) {
                        offer = null; install(a, completed)
                    }
                    synchronized(filesLock) { job = null }
                }
            } catch (e: Exception) {
                file.delete()
                DiagLog.post("update download failed $e")
                main.post {
                    if (me.cancelled || job !== me) return@post
                    synchronized(filesLock) { job = null }
                    progress = null   // the pop-up stays open, so Update can be tapped again
                    Toast.makeText(app, "The update couldn't be downloaded", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun hex(sha: MessageDigest) = sha.digest().joinToString("") { "%02x".format(it) }

    /** Is this exactly the release's file (size and checksum)? */
    private fun valid(file: File, o: Offer): Boolean {
        if (o.size > 0 && file.length() != o.size) return false
        val expected = o.sha256 ?: return false // no checksum published: download again
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val bytes = ByteArray(64 * 1024); while (true) {
            val count = input.read(bytes); if (count < 0) break; sha.update(bytes, 0, count)
        } }
        return hex(sha).equals(expected, ignoreCase = true)
    }

    private fun install(a: MainActivity, f: File) {
        try {
            if (!a.packageManager.canRequestPackageInstalls()) {
                pending = f   // Android asks once per app; onOpen continues when the user comes back
                Toast.makeText(a, "Allow Maps Web to install the update", Toast.LENGTH_LONG).show()
                a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}")))
                return
            }
            installing = f
            a.launchUpdateInstaller(Intent(Intent.ACTION_VIEW)
                .setDataAndType(FileProvider.getUriForFile(a, a.packageName + ".updates", f), "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            pending = null; installing = null
            DiagLog.post("update install failed $e")
            Toast.makeText(a, "The update couldn't be opened", Toast.LENGTH_LONG).show()
        }
    }
}

private val updateText = TextStyle(fontFamily = MapsTypography.family, fontSize = 15.sp, color = Color.Black)
private val updateGray = updateText.copy(fontSize = 13.sp, color = ChromeGlass.gray)

/** updateDialog — white rounded box in the middle: bold "Build N is available", grey "Changes since your build M", the list of
 *  changes (scrolls by itself, so the buttons stay in view), then blue "Update (144 MB)" and "Later"; while downloading
 *  "Downloading… 43%" and blue "Cancel". Hosted by MainActivity. */
@Composable
internal fun UpdateDialog(a: MainActivity) {
    val offer = Updater.offer ?: return
    if (VelaNavigationActivity.isOpen) return
    val progress = Updater.progress
    // Back or a tap outside closes the offer, but never stops a running download by accident (Cancel does that).
    CollectionDialog("Build ${offer.build} is available", { if (Updater.progress == null) Updater.dismiss() }) {
        if (progress == null) {
            BasicText("Changes since your build ${BuildConfig.BUILD_NUMBER}", style = updateGray)
            Box(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) { BasicText(offer.notes, style = updateText) }
            CollectionAction("Update (${offer.size / 1_000_000} MB)") { Updater.download(a, offer) }
            CollectionAction("Later") { Updater.dismiss() }
        } else {
            BasicText("Downloading… $progress%", style = updateText)
            CollectionAction("Cancel") { Updater.dismiss() }
        }
    }
}

/** appSettingsDialog — white rounded box opened by a tap on the profile button: bold "Maps Web", grey "Build N", the green
 *  "Check for updates" switch, the green "Tunnel beacons (test)" switch and blue "Done". */
@Composable
internal fun AppSettingsDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    CollectionDialog("Maps Web", onClose) {
        BasicText(if (BuildConfig.BUILD_NUMBER > 0) "Build ${BuildConfig.BUILD_NUMBER}" else "Test build", style = updateGray)
        SwitchRow("Check for updates", Updater.enabled) { Updater.setEnabled(context, it) }
        // tunnelBeaconsRow — second green switch, off by default (TunnelBeacons.kt)
        var beacons by remember { mutableStateOf(TunnelBeacons.isOn(context)) }
        val ask = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { TunnelBeacons.permissionAnswered() }
        SwitchRow("Tunnel beacons (test)", beacons) {
            beacons = it; TunnelBeacons.setOn(context, it)
            if (it && TunnelBeacons.canAsk(context)) ask.launch(android.Manifest.permission.BLUETOOTH_SCAN)
        }
        CollectionAction("Done", onClick = onClose)
    }
}
