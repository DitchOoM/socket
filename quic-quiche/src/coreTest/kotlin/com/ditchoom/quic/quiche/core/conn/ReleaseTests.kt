package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.RecordingSink
import com.ditchoom.quic.quiche.core.testing.stubClientPaths
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Runnable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** [Release]: quiche's memory is freed once, and only after it was asked; its sink hears it once, whatever the edge's frees threw. */
class ReleaseTests {
    @Test
    fun aReleaseFreesQuichesMemoryOnceAndOnlyAfterItWasAsked() {
        val freed = ArrayList<String>()
        val api =
            object : com.ditchoom.quic.quiche.QuicheApi by StubQuicheApi() {
                override fun connFree(conn: QuicheConn) {
                    freed += "conn"
                }

                override fun recvInfoFree(info: QuicheRecvInfo) {
                    freed += "recv"
                }

                override fun sendInfoFree(info: QuicheSendInfo) {
                    freed += "send"
                }
            }
        val q = QuicheConnRef(api, QuicheConn(1L))
        val path = stubClientPaths(q)
        val sink = RecordingSink()
        val release = Release(q, Qlog.Unbudgeted, sink, ConnLedger())
        release.free(path)
        assertEquals(emptyList(), freed, "nothing asked for a release")
        var then = 0
        release.request { then++ }
        assertEquals(ReleaseAsk.Yes, release.asked())
        release.free(path)
        release.free(path)
        assertEquals(listOf("conn", "recv", "send"), freed)
        assertEquals(1, then)
        assertEquals(1, sink.releases, "the sink hears the release once")
    }

    @Test
    fun quicheFreedAtTheCloseIsNotFreedAgainByTheReleaseWhicheverCameFirst() {
        for (order in QuicheFirst.entries) {
            val freed = ArrayList<String>()
            val q = QuicheConnRef(RecordingFrees(freed), QuicheConn(1L))
            val path = stubClientPaths(q)
            val sink = RecordingSink()
            val release = Release(q, Qlog.Unbudgeted, sink, ConnLedger())
            var then = 0
            when (order) {
                QuicheFirst.BeforeTheAsk -> {
                    release.quicheDone()
                    assertEquals(ReleaseAsk.No, release.asked(), "$order: freeing quiche asks for no release")
                    release.request { then++ }
                }
                QuicheFirst.AfterTheAsk -> {
                    release.request { then++ }
                    release.quicheDone()
                }
            }
            assertEquals(listOf("conn"), freed, "$order: quiche alone is freed at the close")
            assertEquals(1, sink.releases, "$order: the sink hears quiche's free at once")
            assertEquals(ReleaseAsk.Yes, release.asked(), "$order")
            release.free(path)
            release.quicheDone()
            release.free(path)
            assertEquals(listOf("conn", "recv", "send"), freed, "$order: the release frees the infos, and quiche never again")
            assertEquals(1, then, "$order")
            assertEquals(1, sink.releases, "$order: the sink hears it once")
        }
    }

    @Test
    fun aReleaseWhoseEdgeFreesThrewStillTellsItsSinkOnce() =
        recordedBlocking {
            val rig = ConnRig()
            rig.pass(0)
            val planted = IllegalStateException("planted in the edge's frees")
            val thrown = assertFailsWith<IllegalStateException> { rig.conn.release(Runnable { throw planted }) }
            assertSame(planted, thrown)
            rig.conn.release(Runnable { })
            assertEquals(1, rig.sink.releases, "the edge's frees threw: the connection's close would wait on a release never told")
        }
}

private enum class QuicheFirst { BeforeTheAsk, AfterTheAsk }

/** Records each free of a connection or an info into [freed]. */
private class RecordingFrees(
    private val freed: MutableList<String>,
) : com.ditchoom.quic.quiche.QuicheApi by StubQuicheApi() {
    override fun connFree(conn: QuicheConn) {
        freed += "conn"
    }

    override fun recvInfoFree(info: QuicheRecvInfo) {
        freed += "recv"
    }

    override fun sendInfoFree(info: QuicheSendInfo) {
        freed += "send"
    }
}
