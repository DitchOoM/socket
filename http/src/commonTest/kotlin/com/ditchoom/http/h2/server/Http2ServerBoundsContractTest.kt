@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.KiB
import com.ditchoom.http.Origin
import com.ditchoom.http.Responded
import com.ditchoom.http.h2.H2AbuseLimits
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.client.Http2Options
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.serving.VersionRig
import com.ditchoom.http.testkit.server.HttpServerContract
import com.ditchoom.http.testkit.server.ServerClient
import com.ditchoom.http.testkit.server.ServerRig
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.hours

/** The rows of the server contract that wait for a bound ([HttpServerContract]), in virtual time: HTTP/2 between two ends of a [FakeNetwork]. */
@OptIn(ExperimentalCoroutinesApi::class)
class Http2ServerBoundsContractTest {
    /** The same server and client on a [FakeNetwork], in virtual time: a client window of four whole frames, so nothing goes in part. */
    private class VirtualRig(
        private val test: TestScope,
    ) : ServerRig by VersionRig(Http2Client, served = { fail("this rig binds its own server") }) {
        private val net = FakeNetwork(test)
        private val config = net.config()

        override val clock: Clock get() = config.clock

        override suspend fun <T> serving(
            onRequest: suspend ServerExchange.() -> Responded,
            block: suspend ServerClient.() -> T,
        ): T {
            val pump = StandardTestDispatcher(test.testScheduler)
            val served =
                Http2ServerOptions.Default
                    .withDispatcher(pump)
                    .withSettings(H2ServerSettings.Default.withAbuse(H2AbuseLimits.Default.withWindowStallWait(1.hours)))
            net.host("server.test") {
                launch {
                    net
                        .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = config) {
                            serve {
                                ConnectionScope(test.backgroundScope, config)
                                    .serveHttp2(transport(config), served) { onRequest() }
                                    .let { }
                            }
                        }.let { }
                }
            }
            val owner = ConnectionScope(test.backgroundScope, config)
            val options =
                Http2Options.Default.withDispatcher(pump).withSettings(H2Settings.Default.withStreamWindow(64.KiB))
            val connection =
                owner
                    .connectHttp2(
                        net.transport(Dial("server.test", 80), ClientTls.Plaintext, config = config),
                        Origin.Http("server.test"),
                        options,
                    ).fold({ it }, { fail("connect failed: $it") })
            return Http2Client.Client(connection).block()
        }
    }

    private fun virtually(block: suspend HttpServerContract.() -> Unit) = runTest { HttpServerContract(VirtualRig(this)).block() }

    @Test fun aWriteWhoseBoundPassesAnswersItAndTheAnswerGoesOn() = virtually { aWriteWhoseBoundPassesAnswersItAndTheAnswerGoesOn() }

    @Test fun aWriteWhoseBoundPassesPartWayNeverEndsAPartOfAnAnswer() =
        virtually {
            aWriteWhoseBoundPassesPartWayNeverEndsAPartOfAnAnswer()
        }

    @Test fun aWriteUnderAnAnswerTheClientGaveUpSaysSo() = virtually { aWriteUnderAnAnswerTheClientGaveUpSaysSo() }
}
