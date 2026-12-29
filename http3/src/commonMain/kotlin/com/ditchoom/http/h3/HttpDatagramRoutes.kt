@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.webtransport.DatagramDemuxEnd
import com.ditchoom.http.h3.webtransport.DatagramHandoff
import com.ditchoom.http.h3.webtransport.DatagramViolation
import com.ditchoom.http.h3.webtransport.readQuarterId
import com.ditchoom.http.h3.webtransport.receiveDatagrams
import com.ditchoom.http.h3.webtransport.sessionIdOfQuarter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Takes the HTTP datagrams of one request stream, on the connection's one reader: it must not suspend, block, or keep the bytes. */
internal fun interface HttpDatagramSink {
    /** One datagram, [lent] from behind its Quarter Stream ID on. */
    fun deliver(lent: ReadBuffer): DatagramHandoff
}

/** Where the datagrams of the request stream [streamId] go. */
internal class HttpDatagramRoute(
    val streamId: Long,
    val sink: HttpDatagramSink,
)

/**
 * The HTTP datagrams (RFC 9297 section 2.1) of one HTTP/3 connection, whatever protocol's: [run], the connection's one demux coroutine,
 * reads the core's datagram channel, parses each Quarter Stream ID in place, and hands the datagram to that stream's [HttpDatagramRoute]
 * or drops it. A stream with no route (closed, refused, or not arrived yet) is a drop, counted in [unrouted], never an error; only a
 * malformed id is ([DatagramViolation]).
 */
internal class HttpDatagramRoutes(
    private val link: QuicLink,
) {
    // Few routes on a connection: an array scanned by id, so routing boxes no key.
    private val routes = AtomicReference<Array<HttpDatagramRoute>>(emptyArray())
    private val unroutedCount = AtomicLong(0)

    /** How many streams have a route. */
    val size: Int get() = routes.load().size

    /** Datagrams dropped here: for a stream with no route, or one that cannot take one yet. */
    val unrouted: Long get() = unroutedCount.load()

    fun add(route: HttpDatagramRoute) {
        while (true) {
            val now = routes.load()
            if (routes.compareAndSet(now, now + route)) return
        }
    }

    fun remove(route: HttpDatagramRoute) {
        while (true) {
            val now = routes.load()
            if (routes.compareAndSet(now, now.filter { it !== route }.toTypedArray())) return
        }
    }

    /** Reads and routes datagrams until none will arrive, or one is malformed. */
    suspend fun run(): DatagramDemuxEnd {
        var violation: DatagramViolation? = null
        try {
            return coroutineScope {
                val scope = coroutineContext.job
                val stopped =
                    link.receiveDatagrams { lent ->
                        if (violation == null) {
                            readQuarterId(lent, { quarter -> route(sessionIdOfQuarter(quarter), lent) }) {
                                violation = it
                                scope.cancel()
                            }
                        }
                    }
                DatagramDemuxEnd.Stopped(stopped)
            }
        } catch (cancelled: CancellationException) {
            val found = violation ?: throw cancelled
            return DatagramDemuxEnd.Violated(found)
        }
    }

    /** [run]; a malformed datagram is handed to [violated] as HTTP/3's violation. */
    suspend fun run(violated: suspend (Http3Violation) -> Unit) {
        when (val end = run()) {
            is DatagramDemuxEnd.Stopped -> Unit
            is DatagramDemuxEnd.Violated ->
                violated(
                    when (val why = end.violation) {
                        DatagramViolation.TooShort -> Http3Violation.Datagram.DatagramTooShort
                        is DatagramViolation.QuarterIdTooLarge -> Http3Violation.Datagram.DatagramQuarterIdTooLarge(why.quarter)
                    },
                )
        }
    }

    private fun route(
        id: Long,
        lent: ReadBuffer,
    ) {
        val live = routes.load()
        for (route in live) {
            if (route.streamId == id) {
                if (route.sink.deliver(lent) == DatagramHandoff.Dropped) unroutedCount.addAndFetch(1L).let { }
                return
            }
        }
        unroutedCount.addAndFetch(1L).let { }
    }
}
