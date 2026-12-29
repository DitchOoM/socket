@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Where the close a server asked of one of its connections stands. It only moves forward. */
internal enum class ServerCloseStage {
    /** The server asked for no close. */
    Open,

    /** The close is queued for whoever is inside. */
    Asked,

    /** The connection is over inside: its CONNECTION_CLOSE is with the thread inside, not yet handed to the socket. */
    Ran,

    /** Whoever ran the close collected its output, handed it to the socket and left. */
    Out,
}

/** Whether a call moved the stage. */
internal enum class Moved { Yes, No }

/**
 * A connection's [ServerCloseStage]. The loop asks, the thread inside marks the close as run once a serve left the
 * connection over (a graceful close first delivers what was written), and the first thread to leave after collecting
 * the connection's output marks it out. Each step is one compare-and-set from the stage before,
 * so it happens once, and since the stage never goes back, a stage seen once is never seen again.
 */
@Published
internal class ServerCloseCell {
    private val stage = AtomicInt(OPEN)

    fun stage(): ServerCloseStage = ServerCloseStage.entries[stage.load()]

    /** Loop thread. */
    fun ask() {
        stage.compareAndSet(OPEN, ASKED).let { }
    }

    /** Inside. */
    fun ran() {
        stage.compareAndSet(ASKED, RAN).let { }
    }

    /** Inside, after a serve that collected the connection's output: once the connection is over, its close ran. */
    fun collected(life: Life) {
        if (life is Life.Over) ran()
    }

    /** Whoever leaves after collecting the connection's output. */
    fun out(): Moved = if (stage.compareAndSet(RAN, OUT)) Moved.Yes else Moved.No

    /** The connection had ended before the close could run: there is nothing of it to send. */
    fun gone() {
        stage.compareAndSet(ASKED, OUT).let { }
    }
}

/** Inside, once: the server closes the connection with NO_ERROR, as the connection's close choice says. */
internal class ServerCloseWork(
    private val cell: ServerCloseCell,
) : ConnWork() {
    override fun run(inside: Inside) = inside.closeForServer()

    override fun gone(end: ConnEnd) = cell.gone()
}

private const val OPEN = 0
private const val ASKED = 1
private const val RAN = 2
private const val OUT = 3
