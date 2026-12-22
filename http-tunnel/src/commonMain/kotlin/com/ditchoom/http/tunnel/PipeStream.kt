@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
)

package com.ditchoom.http.tunnel

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.pipe.StreamEnder
import com.ditchoom.io.pipe.TunnelPipe
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The stream of a tunnel: its reads and sends are the pipe's, its ends are the carrier's. A graceful [close] says our finish and
 * returns; the goodbye then runs in [scope], bounded by [goodbye]: the peer's end ends it, and an end that does not come in time is
 * [StreamEnder.unanswered] (the stream is reset and its reads end typed). Whatever the reader left unread is closed then.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal open class PipeStream(
    private val pipe: TunnelPipe,
    private val ender: StreamEnder,
    private val scope: CoroutineScope,
    private val policy: Deadline,
) : TunnelStream {
    init {
        pipe.endWith(ender)
    }

    override val readPolicy: Deadline = Deadline.UntilClosed
    override val writePolicy: Deadline = policy

    @com.ditchoom.io.InternalIoApi
    override val scopedReads: ScopedReads get() = pipe.reads

    @com.ditchoom.io.InternalIoApi
    override val scopedSends: ScopedSends get() = pipe.sends

    override suspend fun closeWrite(): Outcome<Unit> = pipe.closeWrite()

    override suspend fun close() {
        pipe.closeWrite().fold({ }, { })
        ender.closed()
        val bound = goodbyeLimit(policy)
        scope
            .launch { if (!pipe.awaitReadsOver(bound)) ender.unanswered() }
            // Whichever way the goodbye ends, and also when its scope was over before it began: the reader is gone, and the memory goes back.
            .invokeOnCompletion { pipe.leave() }
    }

    override fun abort() {
        ender.aborted()
        pipe.leave()
    }
}

/**
 * How long the goodbye of a graceful close may take once everything written is on its way: the stream's write policy, at most
 * [GOODBYE_LIMIT], so a peer that never answers our finish never keeps a closed tunnel's memory or its stream. The same bound the
 * TCP connection's goodbye takes (its policy, at most five seconds).
 */
internal fun goodbyeLimit(policy: Deadline): Duration = minOf(policy.toDuration(), GOODBYE_LIMIT)

internal val GOODBYE_LIMIT = 5.seconds
