package com.ditchoom.http.h2

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * RFC 9113 section 5.1: an endpoint that reset a stream ignores what the peer had in flight on it. A client can have every stream the
 * server allows reset within one round trip, and each may still have its trailers on the way: none of them ends the connection.
 */
class ResetsRememberedTest {
    @Test
    fun theTrailersOfEveryStreamOfTheTableMayCrossItsReset() {
        for (streams in listOf(1, 32, 33, 100, 250)) {
            val settings =
                H2ServerSettings.Default
                    .withMaxConcurrentStreams(streams)
                    .withAbuse(H2AbuseLimits.Default.withResets(H2Rate.Unlimited))
            val rig = ServerRig(settings)
            val ids = (0 until streams).map { 1 + 2 * it }
            for (id in ids) rig.feed(post(id))
            for (id in ids) rig.server.reset(H2Stream(id), H2Code.NoError)
            assertEquals(streams, rig.frames().count { it.type == RST_STREAM }, "$streams streams reset")
            // Sent before the client read the resets.
            for (id in ids) rig.feed(headers(id, END_STREAM, literal("t", "1")))
            assertEquals(-1L, rig.goAwayCode(rig.frames()), "$streams streams")
            assertEquals(false, rig.h.hasRefused || rig.h.isEnded, "$streams streams: the connection runs on")
        }
    }
}
