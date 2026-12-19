@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.Conformance
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Provocation
import com.ditchoom.sansio.Violation
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.launch

/**
 * A typed misbehaving server on this network. It answers the client's reads in turn: [replies] holds what it says after
 * the first read, after the second, and so on; the last answer is the bytes [conformance] says break [leaf]. The app under
 * test dials [host]:[port] as it does in production; the test asserts how the app's end came out (strict: the link ends
 * violated) or that the rule was tolerated (`RecordingObserver.tolerated`, in sans-io-testkit).
 *
 * ```
 * net.violatingServer("broker.test", 1883, config, mqtt, LateDuplicateAck, replies = listOf(listOf(connAck())))
 * ```
 */
fun <V : Violation> FakeNetwork.violatingServer(
    host: String,
    port: Port,
    config: TransportConfig,
    conformance: Conformance<V>,
    leaf: V,
    replies: List<List<ReadBuffer>> = emptyList(),
) {
    val bad =
        when (val provocation = conformance.provoke(leaf)) {
            is Provocation.Bytes -> provocation.bytes
            Provocation.NotByBytes -> throw IllegalArgumentException("${leaf.path} cannot be provoked by bytes alone")
        }
    answers(host, port, config, replies + listOf(listOf(bad)))
}

/** A server on this network that answers the client's n-th read with `replies[n]`, then reads until the client ends. */
fun FakeNetwork.answers(
    host: String,
    port: Port,
    config: TransportConfig,
    replies: List<List<ReadBuffer>>,
) {
    host(host) {
        launch {
            val server = this@answers.allocateServer(TcpConfig.server(config))
            server.bind(BindTo.anyAddress(port)).collect { client ->
                launch {
                    var turn = 0
                    client.readEach {
                        if (turn < replies.size) {
                            val say = replies[turn++]
                            launch { for (bytes in say) client.write(bytes.slice()) }
                        }
                    }
                }
            }
        }
    }
}
