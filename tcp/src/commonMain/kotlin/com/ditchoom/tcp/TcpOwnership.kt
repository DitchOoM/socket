@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.bytes
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.Counted
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * What the owner of a TCP connection holds of it, which the connection's own code (the frame callback, the frame handler) asks
 * of it when code of the app's throws. Set on the connection's reads when the connection is taken onto an owner.
 */
internal interface TcpOwnership {
    /** What a throw out of the connection's block or handler does: resolved once, when the connection was opened. */
    val onThrow: OnThrow

    /**
     * Code of the app's, running for this connection, threw [cause]: ends the connection as [onThrow] says, [OnThrow.Cut] with a
     * reset (no close_notify, no FIN), [OnThrow.Finish] with a graceful close in the background. Its end is `End.Threw` either
     * way. Never suspends; any thread; a second call does nothing.
     */
    fun handlerThrew(cause: Throwable)
}

/** Work the app no longer waits for: the library's one background scope, bounded by whatever limit the work itself keeps. */
private val background = CoroutineScope(SupervisorJob() + TransportConfig.Default.endWork + CoroutineName("tcp-background"))

/** Runs [work] in the background, on the library's IO dispatcher. For ends the caller cannot wait for (a cancel, a throw out of a callback). */
internal fun inBackground(work: suspend () -> Unit) {
    background.launch { work() }
}

/**
 * A connection that can say how many of the bytes it handed to the system the peer has not acknowledged yet: Linux native reads
 * the kernel's send queue (`SIOCOUTQ`: the peer's system has acknowledged every byte when it is empty, which is not the peer's app having read them). Apple
 * has no such counter: what Network.framework still holds is a floor, and it never says [ArrivalAtClose.All]. A connection that cannot (JVM, Android,
 * Node: the system shows no ack counter) does not implement it, and says [ArrivalAtClose.Unseen], never a guess.
 */
internal interface KernelAcks {
    /** Bytes handed to the system and not yet acknowledged by the peer, now; any thread; never suspends. Negative when it cannot be read. */
    fun unackedBytes(): Long
}

/** What this counter of the kernel's shows, as an engine's answer: the count when it can be read, else [ArrivalAtClose.Unseen]. */
internal fun KernelAcks.arrival(): ArrivalAtClose {
    val unacked = unackedBytes()
    return when {
        unacked < 0L -> ArrivalAtClose.Unseen
        unacked == 0L -> ArrivalAtClose.All
        else -> ArrivalAtClose.Missing(Counted.Known(unacked.bytes))
    }
}

/**
 * What a [TcpEngine] knows, when its link is over or about to be cut, of the bytes it handed to the system: one of three, and an engine
 * must say which ([TcpEngine.arrivalAtClose] has no default, so an engine that cannot tell cannot be taken for one that can).
 */
@InternalSocketApi
sealed interface ArrivalAtClose {
    /**
     * Everything that left this engine is known to have arrived at the peer's system (its kernel acknowledged every byte), and the goodbye finished.
     * That is not the peer's application having read them. Only an engine that reads such an acknowledgement count says this.
     */
    data object All : ArrivalAtClose

    /** Some is known to be missing: [bytes] of it, [Counted.NotVisible] when the system shows that some is missing but not how much. */
    class Missing(
        val bytes: Counted,
    ) : ArrivalAtClose

    /** The engine cannot tell whether the last bytes arrived (no acknowledgement counter, or one it can no longer read): the report is `Clean.HandedOver`, never Confirmed. */
    data object Unseen : ArrivalAtClose
}

/**
 * A connection that can say whether its peer goes on taking what was written, also while one write is under way: Linux, Android and the JVM's
 * own loops ask the kernel. One that cannot (Apple, Node, the JVM's NIO2) does not implement it, and a write that is over is the only progress seen there.
 */
@InternalSocketApi
interface SendProgress {
    /** A number that is another one once more of what was written went out to the peer. Any thread; a closed connection's stays the same. */
    suspend fun sendProgress(): Long
}

/** What a graceful close that finished in the background left undelivered. */
internal sealed interface AtClose {
    /** Nothing is known to be missing. */
    data object Nothing : AtClose

    /** The close was cut, by [why], with bytes of an answered write still in the system: how many, the system does not say. */
    class Cut(
        val why: UnfinishedWhy,
    ) : AtClose
}

/** A connection whose system can lose the end of an answered write at the close (Network.framework under TLS), and which knows when it did. */
internal interface LeavesAtClose {
    /** Asked once the link is over. */
    fun leftAtClose(): AtClose
}
