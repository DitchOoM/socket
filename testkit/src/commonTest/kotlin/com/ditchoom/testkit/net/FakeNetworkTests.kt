@file:OptIn(InternalSocketApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.testkit.fault.FaultSchedule
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Untrusted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** An app's server: keeps every line a client says. Its own code, run against the fake network unchanged. */
private class ChatServer(
    private val config: TransportConfig,
    private val net: FakeNetwork,
) {
    val seen = mutableListOf<String>()

    suspend fun serve(port: Int) {
        net.bindTcp(BindTo.anyAddress(Port(port)), ServerTls.Plaintext, config = config) {
            serve {
                var partial = ""
                readEach {
                    partial += readString()
                    while ('\n' in partial) {
                        seen += partial.substringBefore('\n')
                        partial = partial.substringAfter('\n')
                    }
                }
            }
        }
    }
}

/** An app's client: says what it is told on a connection, and dials again when the network is back after the link ended. */
private class ChatClient(
    private val config: TransportConfig,
    private val net: FakeNetwork,
    private val monitor: com.ditchoom.network.NetworkMonitor,
    private val host: String,
    private val port: Int,
) {
    private val outbox = Channel<String>(Channel.UNLIMITED)

    fun say(line: String) {
        outbox.trySend(line)
    }

    suspend fun run() {
        while (true) {
            monitor.state.first { it is NetworkState.Up }
            net.connectTcp(Dial(host, port), ClientTls.Plaintext, config = config) {
                coroutineScope {
                    val sender =
                        launch {
                            for (line in outbox) {
                                val bytes = BufferFactory.Default.allocate((line.length * 3 + 1).bytes)
                                bytes.writeText("$line\n")
                                bytes.resetForRead()
                                write(bytes)
                            }
                        }
                    readEach { }
                    sender.cancel()
                }
            }
            kotlinx.coroutines.delay(1.seconds)
        }
    }
}

class FakeNetworkTests {
    @Test
    fun clientRidesOutAWifiDrop() =
        runTest {
            val net = FakeNetwork(this)
            val config = TransportConfig.Default
            val server = ChatServer(config, net)
            net.host("chat.test") { launch { server.serve(7000) } }
            val client = ChatClient(config, net, net.monitor, "chat.test", 7000)
            backgroundScope.launch { client.run() }
            net.path(oneWay = 40.milliseconds, faults = FaultSchedule { dropEvery(n = 20) })
            client.say("hi")
            advanceTimeBy(1.seconds)
            assertEquals(listOf("hi"), server.seen)
            assertEquals(1, net.liveLinks)

            net.offline()
            assertEquals(0, net.liveLinks)
            advanceTimeBy(30.seconds)
            assertEquals(1, net.dials("chat.test"), "no dial is burnt while the network is offline")

            net.online()
            client.say("again")
            advanceTimeBy(5.seconds)
            assertEquals(2, net.dials("chat.test"))
            assertEquals(listOf("hi", "again"), server.seen)
        }

    @Test
    fun aServerAndAClientMeetWithNoRealSocketsAndNoWaiting() =
        runTest {
            val net = FakeNetwork(this)
            val config = TransportConfig.Default
            val bound = CompletableDeferred<Unit>()
            net.host("fixed.test") {
                launch {
                    net.bindTcp(BindTo.anyAddress(Port(9000)), ServerTls.Plaintext, config = config) {
                        bound.complete(Unit)
                        serve {
                            readEach {
                                val reply = BufferFactory.Default.allocate(8.bytes)
                                reply.writeText("pong")
                                reply.resetForRead()
                                write(reply)
                            }
                        }
                    }
                }
            }
            bound.await()
            val answer =
                net
                    .connectTcp(Dial("fixed.test", 9000), ClientTls.Plaintext, config = config) {
                        val ping = BufferFactory.Default.allocate(8.bytes)
                        ping.writeText("ping")
                        ping.resetForRead()
                        write(ping)
                        var text = ""
                        read(atLeast = 4) { text = readString(4) }
                        text
                    }.fold({ it }, { error("not connected: $it") })
            assertEquals("pong", answer)
            assertEquals(0, testScheduler.currentTime, "a path with no delay costs no virtual time")
        }

    @Test
    fun aConnectFailsAsTheFaultSaysAndTheTimeoutPassesInVirtualTime() =
        runTest {
            val net = FakeNetwork(this)
            val config = TransportConfig.Default.withConnectTimeout(5.seconds)
            net.host("chat.test") { launch { ChatServer(config, net).serve(7000) } }
            net.host("quiet.test") { }

            fun why(outcome: Outcome<Unit, Failure>) = outcome.fold({ error("connected") }, { it })

            net.refuse("chat.test", 7000)
            assertIs<NotOpened.TurnedAway.PortClosed>(
                why(net.connectTcp(Dial("chat.test", 7000), ClientTls.Plaintext, config = config) { }),
            )
            net.restore("chat.test")

            assertIs<NotOpened.TurnedAway.PortClosed>(why(net.connectTcp(Dial("quiet.test", 1), ClientTls.Plaintext, config = config) { }))

            net.unknown("typo.test")
            assertIs<NotOpened.NameNotFound>(why(net.connectTcp(Dial("typo.test", 7000), ClientTls.Plaintext, config = config) { }))

            net.untrusted("chat.test")
            assertIs<Untrusted>(why(net.connectTcp(Dial("chat.test", 7000), ClientTls.Plaintext, config = config) { }))
            net.restore("chat.test")

            val before = testScheduler.currentTime
            net.noAnswer("chat.test")
            assertIs<NotOpened.NoAnswer.Silent>(why(net.connectTcp(Dial("chat.test", 7000), ClientTls.Plaintext, config = config) { }))
            assertEquals(5_000, testScheduler.currentTime - before)
            net.restore("chat.test")

            net.offline()
            assertIs<NotOpened.NoNetwork.NetworkUnreachable>(
                why(net.connectTcp(Dial("chat.test", 7000), ClientTls.Plaintext, config = config) { }),
            )
        }

    @Test
    fun aDroppedRunCostsARetransmitAndEverythingBehindItNeverGoesMissing() =
        runTest {
            val net = FakeNetwork(this)
            val config = TransportConfig.Default
            val server = ChatServer(config, net)
            net.host("chat.test") { launch { server.serve(7000) } }
            net.path(oneWay = 40.milliseconds, faults = FaultSchedule { drop(nth = 1) })
            val client = ChatClient(config, net, net.monitor, "chat.test", 7000)
            backgroundScope.launch { client.run() }
            client.say("a")
            advanceTimeBy(90.milliseconds)
            client.say("b")
            client.say("c")
            advanceTimeBy(100.milliseconds)
            assertEquals(listOf("a"), server.seen, "the dropped run and what follows it wait")
            advanceTimeBy(1.seconds)
            assertEquals(listOf("a", "b", "c"), server.seen, "in order, none missing")
        }

    @Test
    fun aPartitionHoldsBytesUntilItHeals() =
        runTest {
            val net = FakeNetwork(this)
            val config = TransportConfig.Default
            val server = ChatServer(config, net)
            net.host("chat.test") { launch { server.serve(7000) } }
            val client = ChatClient(config, net, net.monitor, "chat.test", 7000)
            backgroundScope.launch { client.run() }
            advanceTimeBy(1.seconds)
            net.partition()
            client.say("held")
            advanceTimeBy(60.seconds)
            assertEquals(emptyList(), server.seen)
            assertEquals(1, net.liveLinks, "a partition is not a lost link")
            net.heal()
            advanceTimeBy(5.seconds)
            assertEquals(listOf("held"), server.seen)
        }

    @Test
    fun aNetworkChangeEndsEveryLinkAndNamesANewNetwork() =
        runTest {
            val net = FakeNetwork(this)
            val config = TransportConfig.Default
            val ended = CompletableDeferred<End>()
            net.host("chat.test") {
                launch {
                    net.bindTcp(
                        BindTo.anyAddress(Port(7000)),
                        ServerTls.Plaintext,
                        config = config,
                    ) { serve { ended.complete(readEach { }) } }
                }
            }
            val before = net.monitor.state.value.networkId
            val client =
                backgroundScope.launch {
                    net.connectTcp(
                        Dial("chat.test", 7000),
                        ClientTls.Plaintext,
                        config = config,
                    ) { readEach { } }
                }
            advanceTimeBy(1.seconds)
            net.changeNetwork()
            val end = assertIs<End.Lost>(ended.await())
            assertEquals(LossKind.NetworkGone, end.why)
            assertTrue(net.monitor.state.value.networkId != before)
            client.cancel()
        }
}
