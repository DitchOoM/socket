@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.h3.AfterGivingUp
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.PROTOCOL_WAIT
import com.ditchoom.http.h3.tooManyGivenUp
import com.ditchoom.io.Deadline
import com.ditchoom.io.within
import com.ditchoom.outcome.End
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/**
 * Runs an established session on its CONNECT stream [connect] until it ends, and answers how; the caller is the CONNECT
 * stream's handler, so nothing of the session outlives it. Three things run in one scope: [block], the app's; the capsule reader; and this coroutine, the only writer of [connect], which writes WT_DRAIN_SESSION when asked
 * and, once the session has ended, what its end puts on the wire. A [block] that throws ends the session as
 * [End.Threw], which carries what it threw; one that returns closes it cleanly, once the peer has what was finished
 * ([WebTransportSessionCore.finish], within [Shutdown.DEFAULT_WITHIN]). The session leaves
 * its table as soon as it has ended; this returns once [block] has returned too.
 */
internal suspend fun WebTransportSessionCore.run(
    connect: RawStream.Both,
    pool: BufferPool,
    config: TransportConfig,
    block: suspend () -> Unit,
): SessionOver {
    val wire = ControlWire(connect, pool, config.writePolicy)
    opened()
    try {
        return coroutineScope {
            val reader = launch { readCapsules(ConnectStreamReader(connect.receive.seam, pool, config.clock), config) }
            val app = launch { settle(blockEnd(block)) }
            val over = writeUntilEnded(wire)
            reader.cancelAndJoin()
            wire.afterEnd(over.owes, Deadline.Within(goodbyeWithin(config.writePolicy.toDuration())))
            closeSent.complete(Unit)
            wireFinished()
            leaveTable()
            app.join()
            over
        }
    } catch (cancelled: CancellationException) {
        val cancel = SessionOver.cancelled(Http3ErrorCode.REQUEST_CANCELLED)
        wire.abandon(
            when (val settled = settle(cancel)) {
                Settled.Won -> cancel.owes
                is Settled.Lost -> settled.over.owes
            },
        )
        closeSent.complete(Unit)
        wireFinished()
        leaveTable()
        throw cancelled
    } finally {
        // Whatever ended this, the wire end is no longer owed: a CONNECT waiting on it must not wait for ever.
        wireFinished()
    }
}

/**
 * [run] for an app's block (the block forms of accept and connect): whatever ends the app's use of the session (the block
 * returned or threw, or the caller was cancelled), what its streams held unread is stopped and given back. [run] ends the
 * session on each of those paths, so the sweep comes after it.
 */
internal suspend fun WebTransportSessionCore.runApp(
    connect: RawStream.Both,
    pool: BufferPool,
    config: TransportConfig,
    block: suspend () -> Unit,
): SessionOver =
    try {
        run(connect, pool, config, block)
    } finally {
        streams.sweep()
    }

private suspend fun WebTransportSessionCore.readCapsules(
    reader: ConnectStreamReader,
    config: TransportConfig,
) {
    try {
        while (true) {
            when (val read = reader.next()) {
                ConnectRead.Drain -> drained(DrainBy.PeerSession)
                is ConnectRead.Over -> {
                    // What the peer sent before it closed is the app's (draft-17 section 6 cuts what has not arrived): a stream that is here already
                    // joins the session first. The wait is as long as that for a stream's first bytes, which is what it waits for.
                    if (read.over.end is End.PeerClosed) {
                        config.clock.within(PROTOCOL_WAIT, elapsed = { }) { table.placed.awaitThoseHere(table.link, id) }
                    }
                    settle(read.over)
                    return
                }
                is ConnectRead.Violated -> {
                    // The first end wins; a violation that did end the session and is the connection's error closes the connection.
                    if (settle(SessionOver.violated(read.rule)) == Settled.Won) {
                        read.rule.connectionError()?.let { table.escalate(it) }
                        if (read.rule is Http3Violation.Abuse.NothingButIgnored &&
                            table.link.givenUp.count() == AfterGivingUp.ConnectionEnds
                        ) {
                            table.escalate(tooManyGivenUp())
                        }
                    }
                    return
                }
            }
        }
    } finally {
        reader.release()
    }
}

private suspend fun WebTransportSessionCore.blockEnd(block: suspend () -> Unit): SessionOver {
    try {
        block()
        // A session that has ended has nothing more to deliver, and what it still holds is its app's to read.
        ifEnded { return it }
        finish(Shutdown.DEFAULT_WITHIN)
        return SessionOver.WeClosedClean
    } catch (cancelled: CancellationException) {
        return SessionOver.cancelled(Http3ErrorCode.REQUEST_CANCELLED)
    } catch (thrown: Throwable) {
        return SessionOver.threw(thrown)
    }
}

// Writes WT_DRAIN_SESSION once when asked, until the session ends; an end seen first wins, so no drain follows a close.
private suspend fun WebTransportSessionCore.writeUntilEnded(wire: ControlWire): SessionOver {
    var drain = DrainWrite.Owed
    while (true) {
        val next =
            select {
                ended.onAwait { OwnerStep.End(it) }
                when (drain) {
                    DrainWrite.Owed -> drainAsked.onAwait { OwnerStep.Drain }
                    DrainWrite.Written -> Unit
                }
            }
        when (next) {
            is OwnerStep.End -> return next.over
            OwnerStep.Drain -> {
                drain = DrainWrite.Written
                when (val refused = wire.drain()) {
                    WireWrite.Taken -> Unit
                    is WireWrite.Refused -> settle(refused.over)
                }
            }
        }
    }
}

private enum class DrainWrite { Owed, Written }

private sealed interface OwnerStep {
    data object Drain : OwnerStep

    class End(
        val over: SessionOver,
    ) : OwnerStep
}
