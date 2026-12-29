package com.ditchoom.io.loop.testkit.script

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest

/** What a poller watches one socket for, and as which token it reports it. */
class ScriptedWatch(
    val socket: ScriptedSocket,
    val token: Int,
    var forReads: Boolean,
    var forWrites: Boolean,
) {
    val readable: Boolean get() = forReads && socket.readable
    val writable: Boolean get() = forWrites && socket.writable
}

/**
 * What several pollers over one [ScriptedSystem] have in common: who is ready, at most [most] a wait. What was ready longest and not reported since
 * comes first, as epoll and kqueue do it: who was reported goes to the end.
 */
class ScriptedWatches(
    private val system: ScriptedSystem,
    private val most: Int = MOST_A_WAIT,
) {
    private val watched = LinkedHashMap<Int, ScriptedWatch>()

    operator fun get(token: Int): ScriptedWatch? = watched[token]

    fun add(watch: ScriptedWatch) {
        watched[watch.token] = watch
    }

    fun remove(token: Int) {
        watched.remove(token)
    }

    /** One wait: [report] is given each ready watch. */
    fun wait(
        until: NextDue,
        report: (ScriptedWatch) -> Unit,
    ): ScriptedSystem.Ended {
        val ended = system.wait(until) { watched.values.any { it.readable || it.writable } }
        if (ended != ScriptedSystem.Ended.Ready) return ended
        val ready = watched.values.filter { it.readable || it.writable }
        val inOrder = ready.sortedBy { it.socket.stamp }
        val now = system.stamp()
        for (i in 0 until minOf(most, inOrder.size)) {
            inOrder[i].socket.stamp = now
            report(inOrder[i])
        }
        return ended
    }

    private companion object {
        /** What one `epoll_wait` of the JDK's selector and of our own epoll poller answers at most. */
        const val MOST_A_WAIT = 1024
    }
}

/** A [Poller] over a [ScriptedSystem]: it watches [ScriptedSocket]s by their [ScriptedSocket.ref], and every change of interest is a call. */
class ScriptedPoller(
    private val system: ScriptedSystem,
    most: Int = MOST_A_WAIT,
) : Poller {
    private val sockets = HashMap<SocketRef, ScriptedSocket>()
    private val watches = ScriptedWatches(system, most)

    /** A new socket of the system, which this poller can watch. */
    fun socket(): ScriptedSocket = system.socket().also { sockets[it.ref] = it }

    override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer {
        val scripted = sockets[socket] ?: return PollerAnswer.Taken
        system.called(SystemCall.Watch, scripted.id)
        watches.add(ScriptedWatch(scripted, token, forReads = true, forWrites = false))
        return PollerAnswer.Taken
    }

    override fun remove(token: Int) {
        val watch = watches[token] ?: return
        system.called(SystemCall.Watch, watch.socket.id)
        watches.remove(token)
    }

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer {
        val watch = watches[token] ?: return PollerAnswer.Taken
        system.called(SystemCall.Watch, watch.socket.id)
        watch.forReads = write != WriteInterest.Alone
        watch.forWrites = write != WriteInterest.None
        return PollerAnswer.Taken
    }

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause {
        ready.clear()
        var cause = WakeCause.Writable
        val ended =
            watches.wait(until) {
                if (it.readable) cause = WakeCause.Readable
                ready.add(it.token)
            }
        return when (ended) {
            ScriptedSystem.Ended.Ready -> cause
            ScriptedSystem.Ended.Woken -> WakeCause.Woken
            ScriptedSystem.Ended.Deadline -> WakeCause.Deadline
        }
    }

    override fun wake() = system.wake()

    override fun close() = Unit

    private companion object {
        const val MOST_A_WAIT = 256
    }
}
