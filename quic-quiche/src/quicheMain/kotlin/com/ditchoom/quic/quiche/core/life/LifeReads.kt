package com.ditchoom.quic.quiche.core.life

/** How a connection that is over ended. */
internal fun endOf(over: Life.Over): ConnEnd =
    when (over) {
        is Life.Lingering -> over.end
        is Life.Ended -> over.end
    }

/** How a connection past its close point ends. */
internal fun endOf(closing: Life.Closing): ConnEnd =
    when (closing) {
        is Life.Flushing -> closing.end
        is Life.Handed -> closing.end
    }

/**
 * What quiche says this turn: still open; draining with no close of ours to send, the peer's CONNECTION_CLOSE having
 * arrived (or quiche's own close gone out); or closed.
 */
internal enum class LifeStep { Open, Draining, Closed }

/** Whether quiche refused what the peer sent, and closes the connection itself. */
internal enum class Refusal { None, ByQuiche }

/** What a serve's flush step did: nothing yet, handed quiche the close to write, or closed quiche with nothing to write. */
internal enum class Flushed { Waiting, Handed, Closed }

/** Whether a connection at [life] is closing because quiche refused what the peer sent. */
internal fun refusalOf(life: Life): Refusal =
    when (life) {
        is Life.Handed ->
            when (val outcome = life.outcome) {
                is CloseOutcome.EndedFirst -> if (outcome.end is ConnEnd.ByLocal) Refusal.ByQuiche else Refusal.None
                CloseOutcome.NotAsked -> Refusal.ByQuiche
                CloseOutcome.Drained, CloseOutcome.LimitReached, CloseOutcome.Immediate -> Refusal.None
            }
        is Life.Running, is Life.Flushing, is Life.Over -> Refusal.None
    }
