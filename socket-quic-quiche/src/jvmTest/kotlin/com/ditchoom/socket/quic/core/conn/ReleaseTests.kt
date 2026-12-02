package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.QuicheConn
import com.ditchoom.socket.quic.QuicheRecvInfo
import com.ditchoom.socket.quic.QuicheSendInfo
import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.core.life.QuicheConnRef
import com.ditchoom.socket.quic.core.testing.ConnRig
import com.ditchoom.socket.quic.core.testing.RecordingSink
import com.ditchoom.socket.quic.core.testing.stubClientPaths
import com.ditchoom.socket.testkit.flight.recordedBlocking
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
            object : com.ditchoom.socket.quic.QuicheApi by StubQuicheApi() {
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
        val release = Release(q, Qlog.Unbudgeted, sink)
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
