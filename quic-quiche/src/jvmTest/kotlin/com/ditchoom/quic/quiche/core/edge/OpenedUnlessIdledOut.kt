package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.StreamNotOpened
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import kotlin.test.fail

/**
 * The stream of a connection whose idle timeout is a second of real time, or null when that second passed before the stream opened (the
 * nightly runs starve the machine on purpose, and three connections of one ending then take 1.5 to 4 s): the connection ended as its row
 * says, only earlier, and its runs are counted like the others'. Every other reason for no stream fails.
 */
internal suspend fun <S> Outcome<S, StreamNotOpened>.openedUnlessIdledOut(): S? =
    getOrElse {
        // End.Lost has no equals: a comparison with a new End.Lost(...) is never true, and so the guard this replaces never held.
        if (it is StreamNotOpened.ConnectionEnded && (it.end as? End.Lost)?.why == LossKind.IdleTimeout) return null
        fail("no stream: $it")
    }
