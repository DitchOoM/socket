@file:OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.io.ExperimentalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.Method
import com.ditchoom.http.Silent
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.wait.Documented
import com.ditchoom.io.testkit.wait.PeerScript
import com.ditchoom.io.testkit.wait.Progress
import com.ditchoom.io.testkit.wait.Reads
import com.ditchoom.io.testkit.wait.ReadsStop
import com.ditchoom.io.testkit.wait.WaitAnswer
import com.ditchoom.io.testkit.wait.WaitReader
import com.ditchoom.io.testkit.wait.WaitRule
import com.ditchoom.io.testkit.wait.WaitSubject
import com.ditchoom.io.testkit.wait.WaitSuite
import com.ditchoom.io.testkit.wait.WaitWire
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private fun ascii(text: String): List<Int> = text.map { it.code }

private fun bufferOf(bytes: List<Int>): ReadBuffer {
    val b = BufferFactory.managed().allocate(bytes.size.bytes)
    for (byte in bytes) b.writeByte(byte.toByte())
    b.resetForRead()
    return b
}

/**
 * A call of the HTTP client with a silence limit: the wait is a setting, and every byte of the call that arrives begins it again. The client's
 * clock goes to each instant at which something may happen (a piece, a limit after a piece), so a scenario of minutes is a handful of steps.
 */
internal abstract class SilentCallWait : WaitSubject {
    override val rule = WaitRule.SinceProgress(setOf(Progress.AnyByte))
    override val documented =
        Documented.Stated(
            "Silence",
            "every byte of THIS call that moves restarts the wait (since the last one, then), on HTTP/2 once its frame header is whole",
        )
    override val reads = Reads.OnePerConnection
    override val readsStop =
        ReadsStop.Cannot(
            "not asked yet: the rig drives the machine without a lane that can hold its receive chunks (open item of the starved-reads work)",
        )

    abstract val origin: Origins

    enum class Origins { Plain, Tls }

    /** The server's end of the connection the call went out on. */
    abstract fun server(rig: ClientRig): MachineHarness

    override fun TestScope.open(script: PeerScript): WaitReader {
        val scope = this
        return WaitReader { limit ->
            val rig = ClientRig(settings = { it.withSilence(Silence.After.of(limit)) })
            val url = if (origin == Origins.Plain) "$PLAIN/" else "$A/"
            val call =
                scope.async {
                    rig.http.send(HttpRequest.of(Method.Get, url)) {
                        val got = ArrayList<Int>()
                        body.readEach { got += List(remaining) { readByte().toInt() } }
                        got
                    }
                }
            scope.runCurrent()
            val link = server(rig)
            scope.runCurrent()
            val began = scope.testScheduler.currentTime.milliseconds
            val instants = (script.pieces.map { it.at } + Duration.ZERO).flatMap { listOf(it, it + limit) }.distinct().sorted()
            var next = 0
            val playing =
                scope.launch {
                    for (instant in instants) {
                        delay(instant + began - scope.testScheduler.currentTime.milliseconds)
                        // A piece due in the instant of a limit is fed a nanosecond before it: the bytes are there when the limit is looked at.
                        val at = Nanos(instant.inWholeNanoseconds)
                        if (instant.isPositive()) rig.clock.advanceTo(Nanos(at.raw - 1))
                        while (next < script.pieces.size && script.pieces[next].at == instant) {
                            link.feed(bufferOf(script.pieces[next++].bytes))
                        }
                        rig.clock.advanceTo(at)
                    }
                }
            val answer =
                when (val result = call.await()) {
                    is HttpResult.Success -> WaitAnswer.Answered(result.value)
                    is HttpResult.NoResponse -> if (result.why is Silent) WaitAnswer.Passed else WaitAnswer.Ended("$result")
                    is HttpResult.Incomplete -> {
                        val why = result.why
                        if (why is End.Lost && why.why == LossKind.CallSilent) WaitAnswer.Passed else WaitAnswer.Ended("$result")
                    }
                    else -> WaitAnswer.Ended("$result")
                }
            playing.cancel()
            rig.cut()
            answer
        }
    }
}

private const val FRAME_HEADER = 9

private const val H1_HEAD = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n"

internal object H1SilentCallWait : SilentCallWait() {
    override val name = "HTTP/1.1 client, a call (Silence)"
    override val origin = Origins.Plain
    override val wire =
        WaitWire(
            answer = ascii(H1_HEAD + "ok"),
            content = ascii("ok"),
            contentFrom = H1_HEAD.length,
            nothing = mapOf("interim head" to ascii("HTTP/1.1 103 Early Hints\r\n\r\n")),
        )

    override fun server(rig: ClientRig): MachineHarness = rig.link(PLAIN)
}

class H1SilentCallWaitTests : WaitSuite(H1SilentCallWait)

internal object H2SilentCallWait : SilentCallWait() {
    override val name = "HTTP/2 client, a call (Silence)"
    override val origin = Origins.Tls

    // HEADERS of stream 1 (`:status 200`), then DATA "ok" with END_STREAM.
    private val head = listOf(0, 0, 1, 1, 4, 0, 0, 0, 1, 0x88)
    override val wire =
        WaitWire(
            answer = head + listOf(0, 0, 2, 0, 1, 0, 0, 0, 1, 'o'.code, 'k'.code),
            content = ascii("ok"),
            contentFrom = head.size + FRAME_HEADER,
            // Which stream a frame is of is known once its header is there: its bytes are the call's from then on.
            lead = head.size + FRAME_HEADER,
        )

    override fun server(rig: ClientRig): MachineHarness = rig.link(A).also { Http2Peer(it).hello() }
}

class H2SilentCallWaitTests : WaitSuite(H2SilentCallWait)
