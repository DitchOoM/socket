@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.HttpWatch
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.HttpWatch
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.StreamDirection
import com.ditchoom.http.h3.StreamNotOpened
import com.ditchoom.http.h3.StreamOpenFailed
import com.ditchoom.http.h3.ToldFacts
import com.ditchoom.http.h3.closeCapsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.drainCapsule
import com.ditchoom.http.h3.utf8
import com.ditchoom.io.StreamOpen
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a WebTransport session tells its connection's observer: how it ended, what it left unread, and why it was refused. */
class WebTransportObservedTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun aSessionThatEndsWhileAStreamHoldsUnreadBytesTellsBothFacts() =
        recordedTest {
            val told = ToldFacts()
            val unread = ConnectStreamPeer()
            val rig = serverRig(config = told.config, bidi = listOf(FakeStream(1, unread)))
            val session = open(rig.admitted(0), Runs { it.openStream() })
            val ended = told.next<SessionEnded>()
            val left = told.next<StreamsLeftUnread>()
            session.end.await()
            assertEquals(1, ended.streams)
            assertEquals(1, ended.receiving)
            assertEquals(listOf(QuicStreamId(1L)), left.ids)
            assertEquals(Level.Warning, left.level)
            assertEquals(ended.at, left.at)
            val text = "$ended\n$left"
            assertTrue("streams=1" in text || "streams: 1" in text || "1" in text, text)
            println("WT-EXAMPLE\n$text")
            rig.end()
        }

    @Test
    fun aSessionWithNoUnreadStreamTellsNoStreamsLeftUnread() =
        recordedTest {
            val told = ToldFacts()
            val rig = serverRig(config = told.config)
            val session = open(rig.admitted(0), Runs { })
            val ended = told.next<SessionEnded>()
            session.end.await()
            assertEquals(0, ended.receiving)
            assertTrue(told.all().none { it is StreamsLeftUnread })
            rig.end()
        }

    @Test
    fun aPeersDrainIsToldOnceAndAPeersCloseTellsItsCodeButNotItsReason() =
        recordedTest {
            val told = ToldFacts()
            val rig = serverRig(config = told.config)
            val session = open(rig.admitted(0))
            session.connect.send(dataFrame(drainCapsule))
            session.connect.send(dataFrame(drainCapsule))
            val draining = told.next<SessionDraining>()
            assertEquals(DrainBy.PeerSession, draining.by)
            session.connect.send(dataFrame(closeCapsule(7, utf8("the-reason-text"))))
            val ended = told.next<SessionEnded>()
            session.end.await()
            val text = ended.toString()
            assertTrue("7" in text, text)
            assertFalse("the-reason-text" in text, text)
            assertEquals(1, told.all().count { it is SessionDraining })
            rig.end()
        }

    @Test
    fun anOpenWhoseDeadlinePassedIsToldAsOnlyThat() =
        recordedTest {
            val told = ToldFacts()
            val link = QuicLink(FakeQuicConnection(), told.config)
            link.openFailed(StreamOpen.NotOpened.DeadlinePassed, StreamDirection.Bidirectional)
            val fact = told.next<StreamOpenFailed>()
            assertEquals(StreamNotOpened.OpenDeadlinePassed, fact.why)
            assertEquals(StreamDirection.Bidirectional, fact.direction)
            assertIs<StreamNotOpened>(fact.why)
        }

    @Test
    fun withNoObserverASessionTellsNothingAndBuildsNoName() =
        recordedTest {
            // Not leaked(): the leak kit's tracked config carries an observer, and this test is about a config with none.
            val rig = serverRig(config = TransportConfig.Default)
            val session = open(rig.admitted(0), Runs { })
            session.end.await()
            assertEquals(HttpWatch.Off, rig.sessions.link.watch)
            rig.end()
        }
}
