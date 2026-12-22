package com.ditchoom.http.testkit

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.SecretFields
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.httpClientThrough
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.SentBytes
import com.ditchoom.testkit.app.AppRun
import com.ditchoom.testkit.app.Capture
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi

/**
 * The app's HTTP client in this run, on [owner]: a real one while the app is recorded, answered from the file in a replay. It speaks HTTP/1.1,
 * which is what a file is served in. Make [owner] with the run's `config`; settings of your own start from [httpSettings].
 *
 * ```kotlin given="run: AppRun, appScope: CoroutineScope"
 * val http = run.httpClient(ConnectionScope(appScope, run.config))
 * println(http.get("https://api.shop.example/orders", Bodies.Text))
 * ```
 */
@ExperimentalHttpApi
@OptIn(InternalSocketApi::class)
fun AppRun.httpClient(
    owner: ConnectionScope,
    settings: HttpSettings = httpSettings,
): HttpClient = owner.httpClientThrough(settings) { to, tls -> transport(to, tls) }

/**
 * The settings the app's `Http` client takes in this run: [HttpSettings.Default] in a replay, and the same keeping every input in the
 * recording in `recordApp` (the bytes written too, so a replay can say the first byte that differs). The app's own code is the same
 * in both:
 *
 * ```kotlin given="run: AppRun, owner: ConnectionScope"
 * val http = run.httpClient(owner, run.httpSettings.withRedirects(Redirects.Off))
 * println(http)
 * ```
 */
@ExperimentalHttpApi
@OptIn(ExperimentalSansIoApi::class, com.ditchoom.sansio.RecordsRealBytes::class)
val AppRun.httpSettings: HttpSettings
    get() = httpSettings(SecretFields.Default)

/**
 * As [httpSettings], for an app with secret fields of its own: the recording has a placeholder for the values of [secretFields].
 *
 * ```kotlin given="run: AppRun, owner: ConnectionScope"
 * val http = run.httpClient(owner, run.httpSettings(SecretFields.Default.with(FieldName("x-api-key"))))
 * println(http)
 * ```
 */
@ExperimentalHttpApi
@OptIn(ExperimentalSansIoApi::class, com.ditchoom.sansio.RecordsRealBytes::class)
fun AppRun.httpSettings(secretFields: SecretFields): HttpSettings =
    when (val kept = capture) {
        Capture.Off -> HttpSettings.Default
        is Capture.Into -> HttpSettings.Default.withReplay(kept.recorder, SentBytes.Keep, secretFields)
    }
