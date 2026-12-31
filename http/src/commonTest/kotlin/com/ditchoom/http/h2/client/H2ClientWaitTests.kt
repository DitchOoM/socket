@file:OptIn(
    ExperimentalCoroutinesApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseLost
import com.ditchoom.io.Deadline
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
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.testkit.ownerOnTheTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private fun bufferOf(bytes: List<Int>): ReadBuffer {
    val b = BufferFactory.managed().allocate(bytes.size.coerceAtLeast(1).bytes)
    for (byte in bytes) b.writeByte(byte.toByte())
    b.resetForRead()
    return b
}

/** The final head of stream 1: HEADERS, END_HEADERS, `:status 200`. */
private val finalHead = listOf(0, 0, 1, 1, 4, 0, 0, 0, 1, 0x88)

/** HEADERS, END_HEADERS, `:status 103` (an interim head). */
private val interimHead = listOf(0, 0, 5, 1, 4, 0, 0, 0, 1, 0x08, 3, '1'.code, '0'.code, '3'.code)

private val ping = listOf(0, 0, 8, 6, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8)

/** A frame of a type this side does not know, which RFC 9113 section 4.1 says to ignore. */
private val unknownFrame = listOf(0, 0, 0, 0xFA, 0, 0, 0, 0, 0)

/** The answer's head on an HTTP/2 client connection, whose wait is [Http2Options.readPolicy]. */
internal object H2ClientHeadWait : WaitSubject {
    override val name = "HTTP/2 client, response head (direct connection)"
    override val readsStop =
        ReadsStop.Cannot(
            "not asked yet: the rig drives the machine without a lane that can hold its receive chunks (open item of the starved-reads work)",
        )
    override val rule = WaitRule.OneEndInAll
    override val documented =
        Documented.Stated(
            "Http2Options.readPolicy",
            "How long [Http2Call.response] waits for the head of the response: one wait in all, which interim heads, pings and parts of a head do not start again",
        )
    override val wire =
        WaitWire(
            answer = finalHead,
            content = listOf(200),
            nothing = mapOf("interim head" to interimHead, "PING" to ping, "unknown frame" to unknownFrame),
        )
    override val reads = Reads.OnePerConnection
    override val tie = Tie.DeadlineFirst

    override fun TestScope.open(script: PeerScript): WaitReader {
        val scope = this
        return object : WaitReader {
            override suspend fun read(deadline: Duration): WaitAnswer {
                // The connection's waits are on the transport's own clock, which moves only when told: it is told the scheduler's time, each millisecond.
                val transportClock = VirtualClock()

                fun follow() = transportClock.advanceTo(Nanos(scope.testScheduler.currentTime * NANOS_PER_MILLI))
                scope.launch {
                    while (true) {
                        follow()
                        delay(1.milliseconds)
                    }
                }
                val net = VirtualTransport(transportClock, LinkInfo.ByteStream, 8 * 1024 * 1024, BufferFactory.managed())
                val owner = scope.ownerOnTheTest()
                val options = Http2Options.Default.withReadPolicy(Deadline.Within(deadline)).withDispatcher(Dispatchers.Unconfined)
                val connecting = scope.async { owner.connectHttp2(net, Origin.Https("example.test"), options) }
                scope.runCurrent()
                val link = net.open()
                Http2Peer(link).hello()
                val connection = connecting.await().fold({ it }, { error("connect: $it") })
                val list = FieldList(BufferFactory.managed())
                val exchange =
                    connection
                        .open(RequestHead(Method.Get, RequestTarget("/"), HttpVersion.Http2, list))
                        .fold({ it }, { error("open: $it") })
                script.playInto(scope) {
                    follow()
                    link.feed(bufferOf(it))
                }
                return exchange.response().fold(
                    { WaitAnswer.Answered(listOf(it.head.status.code)) },
                    { if (it is ResponseLost.NoAnswer.WaitPassed) WaitAnswer.Passed else WaitAnswer.Ended("$it") },
                )
            }
        }
    }
}

private const val NANOS_PER_MILLI = 1_000_000L

class H2ClientHeadWaitTests : WaitSuite(H2ClientHeadWait)
