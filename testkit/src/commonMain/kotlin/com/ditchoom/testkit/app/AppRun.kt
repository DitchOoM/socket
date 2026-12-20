package com.ditchoom.testkit.app

import com.ditchoom.address.Dial
import com.ditchoom.outcome.Handle
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Replayable
import com.ditchoom.sansio.Transport
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope

/** Whether an app run keeps what its protocols did. */
@ExperimentalSansIoApi
sealed interface Capture {
    /** An [AppReplay]: nothing is kept. */
    data object Off : Capture

    /** An [AppRecording]: every protocol's settings keep their inputs in [recorder] (`HttpSettings.withReplay(recorder)`). */
    @Handle
    class Into internal constructor(
        val recorder: Recorder<out Replayable>,
    ) : Capture
}

/**
 * One run of an app's own code: the replay of a test ([AppReplay]) or the recording of a real session ([AppRecording]). The app takes
 * the [config] and [transport] it is given and the settings its protocol's test kit makes of [capture] (`httpSettings` in
 * `:http-testkit`), so the same function is recorded once and replayed in every test:
 *
 * ```
 * suspend fun AppRun.buyTea() { val screen = OrdersScreen(shopApi(this)); screen.open(1); screen.buy("tea") }
 * ```
 */
@ExperimentalSansIoApi
interface AppRun : CoroutineScope {
    /** The configuration the app's connections take. */
    val config: TransportConfig

    /** The scope of what outlives the body: the app's connection owners live in it, and it ends with the body. */
    val backgroundScope: CoroutineScope

    /** What this run keeps of what the app's protocols do. */
    val capture: Capture

    /** A transport to [to]: what the app's client is built on. In a replay it is the test's network; in a recording the real one. */
    fun transport(
        to: Dial,
        tls: ClientTls = ClientTls.Plaintext,
        options: TcpOptions = TcpOptions.Default,
    ): Transport
}
