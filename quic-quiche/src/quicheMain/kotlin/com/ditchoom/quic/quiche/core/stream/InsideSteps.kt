package com.ditchoom.quic.quiche.core.stream

/**
 * The coroutine steps of a connection that run inside it. What resumes one while a turn walks the streams is run once the
 * walk is over, in the same turn: a step never meets a table that is half walked, and what it sends leaves with the turn.
 */
internal sealed interface InsideSteps {
    /** No step was ever asked to run inside. */
    data object None : InsideSteps
}

/** The connection's steps, held by whoever is inside from [gather] to [run]. */
internal interface RunsInside : InsideSteps {
    /** Inside: steps resumed from here on wait for [run]. */
    fun gather()

    /** Inside: runs what waits, and what that resumes, for as long as one turn may take. */
    fun run()
}

/** Inside: [resumes] may resume steps, which run here, after it. */
internal inline fun StreamTable.thenSteps(resumes: () -> Unit) {
    val before = steps
    if (before is RunsInside) before.gather()
    resumes()
    val after = steps
    if (after is RunsInside) after.run()
}
