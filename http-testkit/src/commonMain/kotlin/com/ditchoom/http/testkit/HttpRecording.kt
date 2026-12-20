package com.ditchoom.http.testkit

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.SentBytes
import com.ditchoom.testkit.app.AppRun
import com.ditchoom.testkit.app.Capture

/**
 * The settings the app's `Http` client takes in this run: [HttpSettings.Default] in a replay, and the same keeping every input in the
 * recording in `recordApp` (the bytes written too, so a replay can say the first byte that differs). The app's own code is the same
 * in both:
 *
 * ```
 * val http = owner.http(transport(origin.dial), origin, settings = httpSettings)
 * ```
 */
@ExperimentalHttpApi
@OptIn(ExperimentalSansIoApi::class, com.ditchoom.sansio.RecordsRealBytes::class)
val AppRun.httpSettings: HttpSettings
    get() =
        when (val kept = capture) {
            Capture.Off -> HttpSettings.Default
            is Capture.Into -> HttpSettings.Default.withReplay(kept.recorder, SentBytes.Keep)
        }
