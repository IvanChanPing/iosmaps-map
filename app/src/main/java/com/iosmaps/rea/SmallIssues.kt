package com.iosmaps.rea

/** Shared Rust UI policies from iosmaps-core. Existing Google/Web views and network owners stay in Android.
 * Invocation: Directions, photos, transit and Look Around; native calls copy counted numeric values only.
 * Verification: shared Rust tests and Kotlin syntax; Android linking and real gestures require an app build. */
internal object SmallIssues {
    init { System.loadLibrary("smallissues") }
    external fun values(kind: Int, input: DoubleArray): DoubleArray
    private fun flag(value: Boolean) = if (value) 1.0 else 0.0
    private fun policy(kind: Int, vararg input: Double) = values(kind, input)

    /** GO keeps an edited stop's own point; only a user-location stop uses the captured user fix. */
    fun destination(lat: Double?, lon: Double?, userStop: Boolean, user: Pair<Double, Double>?, same: Boolean,
                    originalLat: Double, originalLon: Double): Pair<Double, Double>? =
        policy(0, lat ?: Double.NaN, lon ?: Double.NaN, originalLat, originalLon, flag(same),
            user?.first ?: Double.NaN, user?.second ?: Double.NaN, flag(userStop)).takeIf { it.size == 2 }?.let { it[0] to it[1] }
    /** Android formats the epoch milliseconds Rust calculates from the selected departure. */
    fun eta(now: Long, departure: Long, seconds: Long) = policy(1, now.toDouble(), departure.toDouble(), seconds.toDouble()).single().toLong()
    fun departure(selected: Long, now: Long) = policy(11, selected.toDouble(), now.toDouble()).single().toLong()
    /** ContentScale.Fit dimensions and pan offsets are pixels, as in the existing photo view. */
    fun pan(imageWidth: Int, imageHeight: Int, width: Int, height: Int, scale: Float, x: Float, y: Float) =
        policy(6, imageWidth.toDouble(), imageHeight.toDouble(), width.toDouble(), height.toDouble(), scale.toDouble(), x.toDouble(), y.toDouble())
    /** Monotonic cache age; an active request cannot admit a duplicate refresh. */
    fun expired(loaded: Long, now: Long, ttl: Long, loading: Boolean) =
        policy(7, loaded.toDouble(), now.toDouble(), ttl.toDouble(), flag(loading)).single() != 0.0
    /** Proximity retains ready content or an active attempt; a completed failure stays retryable. */
    fun reusable(near: Boolean, ready: Boolean, loading: Boolean) = policy(8, flag(near), flag(ready), flag(loading)).single() != 0.0
    /** Updater: a reply counts only while its request is still the newest one. */
    fun current(expected: Int, actual: Int) = policy(9, expected.toDouble(), actual.toDouble()).single() != 0.0
    /** Updater: may this downloaded APK be deleted (installed or superseded, and nothing is using it)? */
    fun reclaim(build: Int, installed: Int, retained: Int, protected: Boolean) =
        policy(13, build.toDouble(), installed.toDouble(), retained.toDouble(), flag(protected)).single() != 0.0
    /** Updater: earliest next request after GitHub's rate limit, from its HTTP headers. */
    fun retryDeadline(now: Long, wall: Long, after: Double?, reset: Double?, remaining: Double?) =
        policy(14, now.toDouble(), wall.toDouble(), after ?: Double.NaN, reset ?: Double.NaN, remaining ?: Double.NaN).single().toLong()
}
