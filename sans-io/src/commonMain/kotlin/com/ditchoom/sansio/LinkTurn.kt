package com.ditchoom.sansio

import com.ditchoom.outcome.Failure

/**
 * One dial of a session, as its transport tells it to whoever observes that transport: [up] when the link is open,
 * [over] when [Transport.run] answered or was cancelled. A turn tells at most one start and one end however the dial ends;
 * [None] tells nothing and is what a transport nobody observes answers.
 */
@ExperimentalSansIoApi
@SubclassOptInRequired(InternalSansIoApi::class)
public interface LinkTurn {
    /** The link is open and the session's machine is about to be reached. Told again by a chain's next rung: once counts. */
    public fun up()

    /** The dial is over with [end]: the answer of [Transport.run], or `End.WeFinished` when it was cancelled. */
    public fun over(end: Failure)

    /** Tells nothing. */
    public object None : LinkTurn {
        override fun up(): Unit = Unit

        override fun over(end: Failure): Unit = Unit

        override fun toString(): String = "LinkTurn.None"
    }
}

/** [at] (a session, a call) runs on [on] (a link, a session) from now: told at each dial, so again after a reconnect. */
@ExperimentalSansIoApi
public class Joined(
    override val at: Where,
    public val on: Where,
) : Fact(),
    SessionObserved {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter): Unit = out.put("on", Shown(on.toString()))

    override fun equals(other: Any?): Boolean = other is Joined && other.at == at && other.on == on

    override fun hashCode(): Int = 31 * at.hashCode() + on.hashCode()
}
