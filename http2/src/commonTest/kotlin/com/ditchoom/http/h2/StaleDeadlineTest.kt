package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A flush that stops early (a header block half written takes every frame before it) still answers when it wants to be woken: never a
 * time that has already passed, which would wake the lane again at once, for ever, until the block ends.
 */
class StaleDeadlineTest {
    private fun big(n: Int): String {
        var x = 5
        return CharArray(n) {
            x = x * 1_103_515_245 + 12_345
            ('!'.code + ((x ushr 16) and 0x7FFF) % 90).toChar()
        }.concatToString()
    }

    private class Quiet(
        private val server: H2Server,
        private val stream: H2Stream,
    ) : RequestEvents {
        override fun piece(content: ByteSegments) = content.close()

        override fun contentEnded(
            end: End,
            trailers: Fields,
        ) = Unit

        override fun ended(end: End) = server.handlerReturned(stream)
    }

    @Test
    fun aWindowStallDeadlinePassedWhileAHeadIsHalfWrittenIsNotAskedAsAWake() {
        lateinit var server: H2Server
        server =
            H2Server(
                H2ServerSettings.Default,
                HttpServerOptions.Default,
                BufferFactory.managed(),
                com.ditchoom.http.HttpWatch.Off,
            ) { _, stream ->
                // Stream 1 answers with content the peer has no window for; stream 3 with a head far over one flush's room.
                if (stream.id == 1) {
                    check(server.respond(stream, responseHead(), Once("body")) == H2Answer.Taken)
                } else {
                    check(
                        server.respond(stream, responseHead(fields = arrayOf("x-big" to big(40_000))), MessageContent.None) ==
                            H2Answer.Taken,
                    )
                }
                Quiet(server, stream)
            }
        val h = MachineHarness(server, VirtualClock(), 1 shl 20, 1 shl 20)
        h.room(1 shl 20)
        // The client's window is zero: the response's content waits, and the wait is due after ServerWaits.write.
        h.feed(buffer(ascii(PREFACE) + settings(0x4 to 0L) + settingsAck + get(1)))
        parseFrames(h.writtenBytes())
        val wait = ServerWaits.Default.write.toDuration()
        h.advance(20.seconds.inWholeNanoseconds)
        // Room for part of the second head only: its block is half written, and stays so.
        h.room(3 * 1024)
        h.feed(buffer(get(3)))
        assertTrue(
            parseFrames(h.writtenBytes()).none { it.flags and END_HEADERS != 0 && it.stream == 3 },
            "the head of stream 3 is half written",
        )
        // The first deadline passes (the one of stream 1's window) with the head still half written.
        h.advance((wait - 20.seconds + 1.seconds).inWholeNanoseconds)
        val next = h.flush()
        val now = h.clock.now().raw
        assertTrue(
            next.fold({ false }, { it.raw > now }, { false }, { false }),
            "wakes at a time after now ($now), not at one already past: $next",
        )
        assertEquals(false, h.isEnded)
    }
}
