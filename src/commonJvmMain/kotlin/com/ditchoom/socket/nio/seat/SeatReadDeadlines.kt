package com.ditchoom.socket.nio.seat

import com.ditchoom.socket.LocalStall
import kotlin.time.Duration

/** Whether a wait's deadline passed, and what the loop showed then. */
internal sealed interface Expiry {
    data object NotExpired : Expiry

    class Fired(
        val due: Long,
        val stall: LocalStall,
    ) : Expiry
}

/** The read's deadline passed while it waited for the loop; [stall] is what the loop showed as it fired. */
internal class ReadDeadlineExpired(
    val due: Long,
    val stall: LocalStall,
) : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
}

/** The seat's one read deadline: made once, armed only while a read waits. */
internal interface ReadDeadlines {
    /** The time a wait that begins now and lasts [timeout] is due, strictly later than the last one named. */
    fun dueIn(timeout: Duration): Long

    /** Arms the deadline for [due]; called once the wait is published. */
    fun arm(due: Long)

    /** The wait ended, whichever way. */
    fun disarm()

    object None : ReadDeadlines {
        override fun dueIn(timeout: Duration): Long = error("no deadline")

        override fun arm(due: Long) = error("no deadline")

        override fun disarm() = error("no deadline")
    }
}
