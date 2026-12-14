@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.readEach
import com.ditchoom.io.send
import com.ditchoom.sansio.Conformance
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.PeerRuleTolerated
import com.ditchoom.sansio.Violation
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A typed misbehaving server on this network: it says [preamble] (the well-behaved start: a CONNACK, a handshake), then
 * the bytes [conformance] says break [leaf], and stays up. The app under test dials [host]:[port] as it does in
 * production; the test asserts how the app's end came out (strict: the link ends violated) or that the rule was
 * tolerated ([RecordingObserver.tolerated]).
 *
 * ```
 * net.violatingServer("broker.test", 1883, config, MqttConformance, LateDuplicateAck, preamble = { listOf(connAck()) })
 * ```
 */
fun <V : Violation> FakeNetwork.violatingServer(
    host: String,
    port: Int,
    config: TransportConfig,
    conformance: Conformance<V>,
    leaf: V,
    preamble: () -> List<ReadBuffer> = { emptyList() },
) {
    val bad = conformance.provoke(leaf) ?: throw IllegalArgumentException("${leaf.path} cannot be provoked by bytes alone")
    servesThen(host, port, config, preamble() + bad)
}

/** A server on this network that says [script] to every client, in order, then reads until the client ends. */
fun FakeNetwork.servesThen(
    host: String,
    port: Int,
    config: TransportConfig,
    script: List<ReadBuffer>,
) {
    host(host) {
        launch {
            val server = this@servesThen.allocateServer(config)
            server.bind(port).collect { client ->
                launch {
                    for (bytes in script) client.send(bytes.slice())
                    client.readEach { }
                }
            }
        }
    }
}

/** An [Observer] that keeps what it saw, for a test to assert; deliver with the config's lane as usual. */
@OptIn(ExperimentalAtomicApi::class)
class RecordingObserver : Observer {
    private val kept = AtomicReference<List<Observed>>(emptyList())

    override fun seen(event: Observed) {
        while (true) {
            val now = kept.load()
            if (kept.compareAndSet(now, now + event)) return
        }
    }

    val events: List<Observed> get() = kept.load()

    /** The rules the app let pass, in order. */
    val tolerated: List<PeerRuleTolerated> get() = events.filterIsInstance<PeerRuleTolerated>()
}
