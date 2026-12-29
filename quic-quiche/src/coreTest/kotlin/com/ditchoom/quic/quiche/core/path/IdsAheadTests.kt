package com.ditchoom.quic.quiche.core.path

import com.ditchoom.quic.quiche.MultipathId
import com.ditchoom.quic.quiche.PathIdLimit
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import kotlin.test.Test
import kotlin.test.assertEquals

/** How many ids an endpoint gives for the paths to come: two for each, however late the peer allows the first. */
class IdsAheadTests {
    private val quiche = PathIds()
    private val ahead = IdsAhead(QuicheConnRef(quiche, QuicheConn(1L)))

    /** Asks for what is wanted, and gives it. */
    private fun given(): List<Int> {
        val given = ArrayList<Int>()
        ahead.wanted { path ->
            given += path.value
            quiche.given[path.value]++
        }
        return given
    }

    @Test
    fun eachPathToComeGetsTwoIdsOnce() {
        quiche.limit = 2
        assertEquals(listOf(1, 1, 2, 2), given())
        assertEquals(emptyList(), given())
        quiche.given[1] = 1
        assertEquals(listOf(1), given(), "one was retired")
        quiche.limit = 3
        assertEquals(listOf(3, 3), given())
    }

    /** A peer whose first limit is 0 says later how many it allows: it is asked for no more ids than any other. */
    @Test
    fun aPeerThatAllowsPathsLaterGetsNoMoreIds() {
        assertEquals(emptyList(), given())
        quiche.limit = 2
        assertEquals(listOf(1, 1, 2, 2), given())
        assertEquals(emptyList(), given(), "asked for again, they would be routed for nothing")
    }

    /** quiche that takes four ids for each path up to [limit]. */
    private class PathIds : QuicheApi by StubQuicheApi() {
        var limit = 0
        val given = IntArray(8)

        override fun connMaxPathId(conn: QuicheConn) = PathIdLimit(limit.toLong())

        override fun connScidsLeftOnPath(
            conn: QuicheConn,
            path: MultipathId,
        ): Long = if (path.value > limit) 0L else 4L - given[path.value]
    }
}
