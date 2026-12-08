@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicUnreadAtClose
import com.ditchoom.socket.quic.core.observe.Queue
import kotlinx.coroutines.flow.update
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** The lends that kept bytes when their connection ended, newest first; or none ever again once the caller let go. */
private sealed interface KeptLends {
    data object None : KeptLends

    data object LetGo : KeptLends

    class More(
        val lend: ReadLend,
        val rest: KeptLends,
    ) : KeptLends
}

/** Whether a lend's kept bytes wait for a read after the end, or the caller already let the connection go. */
internal enum class KeptWait { Waits, LetGo }

/**
 * The streams whose read buffer kept bytes when the connection ended: bytes a block left unread, which the stream's
 * next read is lent. A stream nobody reads again is found here when the caller lets the ended connection go, so its
 * buffer goes back then. Any thread.
 */
@Queue
internal class KeptAtEnd {
    private val lends = AtomicReference<KeptLends>(KeptLends.None)

    /** [lend] keeps bytes after the end; [KeptWait.LetGo] when the caller let the connection go first. */
    fun add(lend: ReadLend): KeptWait {
        while (true) {
            when (val now = lends.load()) {
                is KeptLends.LetGo -> return KeptWait.LetGo
                is KeptLends.None, is KeptLends.More -> if (lends.compareAndSet(now, KeptLends.More(lend, now))) return KeptWait.Waits
            }
        }
    }

    /** The caller is done with the ended connection: every buffer that still keeps bytes goes back. */
    fun letGoAll() {
        var next = lends.exchange(KeptLends.LetGo)
        while (true) {
            when (val now = next) {
                is KeptLends.More -> {
                    now.lend.letGo()
                    next = now.rest
                }
                is KeptLends.None, is KeptLends.LetGo -> return
            }
        }
    }
}

/** After the end: [lend] keeps bytes of [stream] for its next read, so the stream is unread; freed when the caller let go. */
internal fun EdgeState.keeps(
    stream: QuicStreamId,
    lend: ReadLend,
) {
    when (kept.add(lend)) {
        KeptWait.LetGo -> lend.letGo()
        KeptWait.Waits ->
            unread.update { was ->
                when (was) {
                    is QuicUnreadAtClose.Unread -> if (stream in was.streams) was else QuicUnreadAtClose.Unread(was.streams + stream)
                    is QuicUnreadAtClose.AllRead -> QuicUnreadAtClose.Unread(setOf(stream))
                    is QuicUnreadAtClose.ConnectionOpen -> was
                }
            }
    }
}
