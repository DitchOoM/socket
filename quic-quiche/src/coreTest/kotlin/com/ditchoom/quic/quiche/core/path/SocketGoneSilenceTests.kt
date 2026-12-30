package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.silenceFactsOf
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** The silence watch of a client whose socket is gone, driven by hand: nothing but another socket makes its path answer. */
class SocketGoneSilenceTests {
    private val api = StubQuicheApi()
    private val news = PathNewsCell()
    private val watch = PathSilence(silenceFactsOf(api), SilenceRule(Silence.On, Span(30 * SECOND), news, AS_MEANT))

    @Test
    fun aDatagramReadBeforeTheSocketDiedDoesNotMakeItsPathAnswer() {
        watch.baseline()
        watch.socketGone(Nanos(SECOND))
        watch.answered(Nanos(SECOND))
        assertSame(PathNews.Silent, news.read())
        watch.newPath(Nanos(2 * SECOND))
        assertSame(PathNews.Silent, news.read())
        watch.carried(Nanos(3 * SECOND))
        assertSame(PathNews.Unheard, news.read())
        watch.answered(Nanos(4 * SECOND))
        assertSame(PathNews.Answering, news.read())
    }

    /** Data handed over counts for nothing without a socket: the path is not late, and no wake is asked for it. */
    @Test
    fun aGoneSocketIsNeverLate() {
        watch.baseline()
        watch.handed(Nanos(SECOND), data = 1, pings = 0)
        watch.socketGone(Nanos(SECOND))
        watch.verdict(Nanos(60 * SECOND))
        assertSame(PathNews.Silent, news.read())
        assertEquals(1L, news.told().silences)
    }

    private companion object {
        const val SECOND = 1_000_000_000L
    }
}
