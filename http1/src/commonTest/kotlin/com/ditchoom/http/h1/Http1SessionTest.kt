@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.startOn
import kotlin.test.Test
import kotlin.test.assertTrue

/** The one session class the pooled client and a replay both use tells a failed connection's own failure, not the generic abort. */
class Http1SessionTest {
    @Test
    fun aConnectionThePeerBrokeEndsWithTheFailureTheMachineRecorded() {
        val memory = BufferFactory.managed()
        val session = Session(Http1Session(H1Settings.Default, memory), Replaying.Off)
        val transport = VirtualTransport(VirtualClock(), memory)
        val run = session.startOn(transport)
        val link = transport.open()
        transport.advance(1_000)
        link.feed("nobody asked for this\r\n")
        assertTrue(run.isOver)
        val last = run.closed.last
        assertTrue(last is End.Broke, "the machine's violation, not the link's abort: $last")
    }
}
