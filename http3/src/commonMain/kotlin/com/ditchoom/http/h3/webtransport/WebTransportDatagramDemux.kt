@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.io.datagram.DatagramReceipt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Why the connection's datagram demux stopped. */
internal sealed interface DatagramDemuxEnd {
    /** No datagram will arrive, as [why] says. */
    class Stopped(
        val why: DatagramReceipt.Closed,
    ) : DatagramDemuxEnd

    /** A datagram broke RFC 9297's framing: the HTTP/3 connection closes with [violation]'s code. */
    class Violated(
        val violation: DatagramViolation,
    ) : DatagramDemuxEnd
}

/**
 * The datagrams of one HTTP/3 connection: [register] gives a session its [SessionDatagrams], and [run], the connection's
 * one demux coroutine, reads the core's datagram channel, parses each Quarter Stream ID in place, and routes the
 * datagram to that session or drops it. A session that ended (its id stays valid, draft-17 §4) or that was never
 * registered is a drop, counted in [unrouted], never an error; only a malformed id is ([DatagramViolation]).
 */
internal class WebTransportDatagramDemux(
    private val link: QuicLink,
    /** Makes the queued sessions' slot rings. */
    private val factory: BufferFactory,
) {
    // Few sessions (one without flow control): an array scanned by id, so routing boxes no key.
    private val sessions = AtomicReference<Array<SessionDatagrams>>(emptyArray())
    private val unroutedCount = AtomicLong(0)

    /** How many sessions are registered to receive. */
    internal val registered: Int get() = sessions.load().size

    /** Datagrams dropped here: for a session that is unknown, ended, or cannot take one yet. */
    val unrouted: Long get() = unroutedCount.load()

    /** [core]'s datagrams, queued up to [bound] and read with `receive`. */
    fun registerQueued(
        core: WebTransportSessionCore,
        carried: LinkDatagrams.Negotiated,
        bound: DatagramQueueBound = DatagramQueueBound.Default,
    ): SessionDatagrams.Queued = add(SessionDatagrams.Queued(core, carried, factory, bound), core)

    /** [core]'s datagrams, each lent to [receiver] on the demux coroutine: it must not suspend, block, or keep the bytes. */
    fun registerDirect(
        core: WebTransportSessionCore,
        carried: LinkDatagrams.Negotiated,
        receiver: WebTransportDatagramReceiver,
    ): SessionDatagrams.Direct = add(SessionDatagrams.Direct(core, carried, receiver), core)

    private fun <S : SessionDatagrams> add(
        session: S,
        core: WebTransportSessionCore,
    ): S {
        while (true) {
            val now = sessions.load()
            if (sessions.compareAndSet(now, now + session)) break
        }
        // Registered before the handler: a session that ended already runs it at once and removes what was just added.
        val leave = {
            session.ended()
            while (true) {
                val now = sessions.load()
                if (sessions.compareAndSet(now, now.filter { it !== session }.toTypedArray())) break
            }
        }
        core.ended.invokeOnCompletion { leave() }
        // A session whose CONNECT was refused never ends, so it leaves here.
        core.refused.invokeOnCompletion { leave() }
        return session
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

    private fun route(
        id: Long,
        lent: ReadBuffer,
    ) {
        val live = sessions.load()
        for (session in live) {
            if (session.sessionId == id) {
                if (session.deliver(lent) == DatagramHandoff.Dropped) unroutedCount.addAndFetch(1L)
                return
            }
        }
        unroutedCount.addAndFetch(1L)
    }
}
