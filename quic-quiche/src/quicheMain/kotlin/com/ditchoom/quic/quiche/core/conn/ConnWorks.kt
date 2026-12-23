package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.LoopPort
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.NextPass

/** Puts a connection in the loop's next pass. One per connection, queued at most once at a time. */
internal class ServeConn(
    private val conn: Conn,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = conn.touchedByLoop()

    override fun gone(end: ConnEnd) = conn.loopGone()
}

/** [work] for [conn] in the loop's next pass, whoever is inside now: one inside does all the work it finds before it leaves. */
internal class NextPassWork(
    private val conn: Conn,
    private val work: ConnWork,
) : LoopWork(),
    NextPass {
    override fun submit() = conn.submitNextPass(this)

    override fun run(port: LoopPort<LoopWork, ConnEnd>) = conn.submitFromLoop(work)

    override fun gone(end: ConnEnd) = conn.submit(work)
}

/** Inside: the connection's deadline fell due. One per connection. Once it has ended, its linger's deadline serves it instead. */
internal class TimerWork(
    private val conn: Conn,
) : ConnWork() {
    override fun run(inside: Inside) = conn.timerFiredInside()

    override fun gone(end: ConnEnd) = conn.timerFiredAfterEnd()
}

/** Inside, once: the loop or the socket ends the connection with [end]. */
internal class EndWork(
    private val end: ConnEnd,
) : ConnWork() {
    override fun run(inside: Inside) = inside.end(end)

    override fun gone(end: ConnEnd) = Unit
}

/** Whether a [ServeConn] or a [TimerWork] is queued already: each is queued once at a time. */
internal const val IDLE = 0
internal const val QUEUED = 1

/** The token of every caller that enters a connection in place. */
internal const val CALLER_TOKEN = 1L
