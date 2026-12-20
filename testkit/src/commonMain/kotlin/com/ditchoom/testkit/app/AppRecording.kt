@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.testkit.app

import com.ditchoom.address.Dial
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Replayable
import com.ditchoom.sansio.Transport
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.Reach
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.transport
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * One recording of an app's real session ([recordApp]): the app's own code runs on the real network, with [config] and a [transport]
 * of the operating system's sockets, and every protocol whose settings take [capture] keeps its inputs in the recording.
 */
class AppRecording internal constructor(
    scope: CoroutineScope,
    override val config: TransportConfig,
    recorder: Recorder<out Replayable>,
    private val reach: Reach,
) : AppRun,
    CoroutineScope by scope {
    override val capture: Capture = Capture.Into(recorder)

    override val backgroundScope: CoroutineScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    private val dialed = AtomicReference<List<String>>(emptyList())

    /** The addresses (`host:port`) the app made transports to, in order: where a protocol's connections went. */
    internal fun dials(): List<String> = dialed.load()

    override fun transport(
        to: Dial,
        tls: ClientTls,
        options: TcpOptions,
    ): Transport {
        val address = "${to.identity.certificateHost}:${to.primaryPort.number}"
        while (true) {
            val was = dialed.load()
            if (address in was || dialed.compareAndSet(was, was + address)) break
        }
        return TcpConnection.transport(to, config, tls, options, reach)
    }
}
