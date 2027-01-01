@file:OptIn(
    ExperimentalCoroutinesApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.server.H3ServerSettings
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.http.h3.server.Http3Told
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.testkit.wait.Documented
import com.ditchoom.io.testkit.wait.PeerScript
import com.ditchoom.io.testkit.wait.Reads
import com.ditchoom.io.testkit.wait.ReadsStop
import com.ditchoom.io.testkit.wait.Tie
import com.ditchoom.io.testkit.wait.WaitAnswer
import com.ditchoom.io.testkit.wait.WaitReader
import com.ditchoom.io.testkit.wait.WaitRule
import com.ditchoom.io.testkit.wait.WaitSubject
import com.ditchoom.io.testkit.wait.WaitSuite
import com.ditchoom.io.testkit.wait.WaitWire
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlin.test.AfterTest
import kotlin.time.Duration

private fun TestScope.h3Config(): TransportConfig =
    TransportConfig.Default
        .leaked()
        .withClocks(testScheduler.virtualClocks())
        .withWorkers(StandardTestDispatcher(testScheduler))

private val h3Get = listOf(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "/")
private val h3Grease = listOf(0x21, 0)
private val h3GreaseWithPayload = listOf(0x21, 2, 0x61, 0x62)

/** The content of a message, read a byte at a time with a deadline of the call (client response bodies and server request bodies alike). */
internal object H3ContentWait : WaitSubject {
    override val name = "HTTP/3 message content"
    override val readsStop =
        ReadsStop.Cannot(
            "the wait is the deadline of one call of the handler: while it does not read there is no call that waits",
        )
    override val rule = WaitRule.OneEndInAll
    override val documented =
        Documented.Stated("Deadline.Within (io), applied by H3MessageReader", "Each call waits at most [duration], in all.")
    override val wire =
        WaitWire(
            answer = listOf(0x00, 0x01, 0x61),
            content = listOf(0x61),
            contentFrom = 2,
            nothing =
                mapOf(
                    "empty DATA frame" to listOf(0x00, 0x00),
                    "unknown frame" to h3Grease,
                    "unknown frame with a payload" to h3GreaseWithPayload,
                ),
        )

    // A byte due in the instant of a read's own deadline is taken by that read: the wait ends at its WaitEnd, which is measured on the
    // connection's clock alone, and the fake peer answers a byte that is due then before the deadline looks. (Until the body followed the
    // connection's clock this row read DeadlineFirst only because real microseconds, taken off the wait, made it end a hair early.)
    override val tie = Tie.BytesFirst

    override fun TestScope.open(script: PeerScript): WaitReader {
        val config = h3Config()
        val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = FixtureBuffers)
        val peer = TimedPeer(testScheduler, script.gaps())
        val message =
            H3MessageReader(
                Http3StreamReader(h3StreamOf(FakeReceive(3, peer, clock = config.clock), pool, config), StreamFrames.Message),
                Duration.INFINITE,
                { throw AssertionError("no field section was sent") },
                BodyBound.Unbounded,
                Http3FrameContext.REQUEST_BODY,
                {},
                BufferFactory.managed(),
            )
        return object : WaitReader {
            override suspend fun read(deadline: Duration): WaitAnswer =
                message.body.read(Deadline.Within(deadline)) { readByte().toInt() }.fold(
                    { WaitAnswer.Answered(listOf(it)) },
                    { if (it is DeadlinePassed) WaitAnswer.Passed else WaitAnswer.Ended("$it") },
                )
        }
    }
}

class H3ContentWaitTests : WaitSuite(H3ContentWait) {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()
}

private fun open(vararg streams: QuicIncomingStream) =
    flow {
        for (stream in streams) emit(stream)
        awaitCancellation()
    }

/** A request's head on a server stream: the wait is the server's option, [ServerWaits.head]. */
internal object H3ServerHeadWait : WaitSubject {
    override val name = "HTTP/3 server, request head"
    override val readsStop =
        ReadsStop.Cannot(
            "the head is read by the connection's own loop, with no application read before it; the QUIC credit that unread data of other streams uses up is not modelled by this fake connection (open item, see :quic-quiche)",
        )
    override val rule = WaitRule.OneEndInAll
    override val documented =
        Documented.Stated(
            "ServerWaits.head",
            "How long a request's head may take, from its first byte until it is whole",
        )
    override val wire =
        WaitWire(
            answer = H3Wire.headers(*h3Get.toTypedArray()),
            content = listOf(1),
            nothing = mapOf("unknown frame" to h3Grease, "unknown frame with a payload" to h3GreaseWithPayload),
        )
    override val reads = Reads.OnePerConnection

    override fun TestScope.open(script: PeerScript): WaitReader {
        val scope = this
        return object : WaitReader {
            override suspend fun read(deadline: Duration): WaitAnswer {
                val config = h3Config()
                val answered = CompletableDeferred<WaitAnswer>()
                val peer = TimedPeer(scope.testScheduler, script.gaps(), whenEnded = { answered.complete(WaitAnswer.Passed) })
                val options =
                    Http3Told(
                        waits = ServerWaits.Default.withHead(deadline).withContent(deadline),
                        http3 = H3ServerSettings.Default.withQpackCapacity(4096.bytes),
                    )
                val sinks =
                    ArrayDeque<QuicSendStream>(
                        serverUniIds.dropLast(1).map { FakeSend(it, ScriptedPeer(emptyList())) } + FakeSend(11, ScriptedPeer(emptyList())),
                    )
                val connection =
                    FakeQuicConnection(
                        sinks,
                        open(
                            peerStream(6, TimedPeer(scope.testScheduler, emptyList()), config.clock),
                            peerStream(0, peer, config.clock),
                        ),
                    )
                return coroutineScope {
                    launch {
                        Http3ServerConnection(
                            this,
                            QuicLink(connection, config),
                            config,
                            4096.bytes,
                            {
                                answered.complete(WaitAnswer.Answered(listOf(1)))
                                respond(h3Head(Status(200)))
                            },
                            options = options,
                        ).serve()
                    }
                    answered.await().also { coroutineContext.job.cancelChildren() }
                }
            }
        }
    }
}

class H3ServerHeadWaitTests : WaitSuite(H3ServerHeadWait) {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()
}

/** The final head of an answer on a client, whose wait is the connection's read policy. */
internal object H3ClientHeadWait : WaitSubject {
    override val name = "HTTP/3 client, response head"
    override val readsStop =
        ReadsStop.Cannot(
            "the wait is the deadline of one call that asks for the response: while this side does not read there is no call",
        )
    override val rule = WaitRule.OneEndInAll
    override val documented =
        Documented.Stated(
            "Http3Connection.readConnectHead and request, over the config's read policy",
            "Interim responses are skipped, and all of it is one wait",
        )
    override val wire =
        WaitWire(
            answer = H3Wire.headers(":status" to "200"),
            content = listOf(200),
            nothing =
                mapOf(
                    "interim head" to H3Wire.headers(":status" to "103"),
                    "unknown frame" to h3Grease,
                ),
        )
    override val reads = Reads.OnePerConnection

    override fun TestScope.open(script: PeerScript): WaitReader {
        val scope = this
        return object : WaitReader {
            override suspend fun read(deadline: Duration): WaitAnswer {
                val config = h3Config().withReadPolicy(Deadline.Within(deadline))
                val peer = TimedPeer(scope.testScheduler, script.gaps())
                val connection =
                    FakeQuicConnection(
                        uniSinks(*clientUniIds),
                        incoming = open(H3Wire.control(3), peerStream(7, TimedPeer(scope.testScheduler, emptyList()), config.clock)),
                        bidi = ArrayDeque(listOf(FakeStream(0, peer, config.clock))),
                    )
                return coroutineScope {
                    try {
                        val response =
                            bootstrapClient(
                                this,
                                connection,
                                config,
                            ).request(Http3Request(Method.Get, Authority("h.test"), RequestTarget("/")))
                        WaitAnswer.Answered(listOf(response.status.code))
                    } catch (passed: Http3TransportException) {
                        if (passed.failure is Http3TransportFailure.NotNow.ReadDeadlinePassed) {
                            WaitAnswer.Passed
                        } else {
                            WaitAnswer.Ended(
                                "${passed.failure}",
                            )
                        }
                    }.also { coroutineContext.job.cancelChildren() }
                }
            }
        }
    }
}

class H3ClientHeadWaitTests : WaitSuite(H3ClientHeadWait) {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()
}
