package com.iosmaps.rea

import android.util.Log

/**
 * Purpose: retain bounded developer diagnostics locally without uploading app data.
 * Invocation: existing post/log callers in the map UI and controllers.
 * Contract: DEBUG-only Android logcat; no server, worker, queue or retained context.
 * Verification: caller signatures preserved; GitHub builds validate compilation.
 */
object DiagLog {
    fun post(msg: String) {
        if (BuildConfig.DEBUG) Log.i("iosmaps-map", "${System.currentTimeMillis()} ${msg.take(300)}")
    }

    /** Purpose: retain the controller adapter. Invocation: existing tagged log callers.
     * Contract: delegates to the same DEBUG-only local sink and 300-character cap.
     * Verification: unchanged signature; release builds do not emit these messages. */
    fun log(tag: String, vararg fields: String) {
        if (BuildConfig.DEBUG) post("$tag ${fields.joinToString(" ")}")
    }
}
