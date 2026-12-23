@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.udp.nw.nw_udp_cancel
import com.ditchoom.udp.nw.nw_udp_create_in_place_of
import com.ditchoom.udp.nw.nw_udp_receive
import com.ditchoom.udp.nw.nw_udp_set_path_handler
import com.ditchoom.udp.nw.nw_udp_set_state_handler
import com.ditchoom.udp.nw.nw_udp_start
import com.ditchoom.udp.nw.nw_udp_try_again
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import platform.Foundation.NSData
import platform.Network.nw_connection_t
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_after
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_time

/**
 * Who hears what a receive of [from] came to, for [sink]. One object for the life of a connection, so an arrival makes none of its own.
 */
internal interface NwWireAnswers {
    fun content(
        from: NwUdpWire,
        sink: NwReceiveSink,
        content: NSData,
    )

    /** Neither content nor an error. */
    fun nothing(
        from: NwUdpWire,
        sink: NwReceiveSink,
    )

    fun refused(
        from: NwUdpWire,
        sink: NwReceiveSink,
        domain: Int,
        code: Int,
    )
}

/** What [NwUdpConnection] asks of one Network.framework connection. The answers come on Network.framework's queue, in any thread. */
internal interface NwUdpWire {
    /** What a send and an address lookup are asked of. */
    val connection: nw_connection_t

    /** Who hears of the state from now on, in place of whoever did. */
    fun onState(handler: NwStateHandler)

    /** Who hears which route it takes. */
    fun onPath(handler: (Long) -> Unit)

    fun start()

    /** Ends a started connection: its state is `cancelled` then, some time after this returns. */
    fun cancel()

    /** Has a connection that waits try at once. */
    fun tryAgain()

    /** One receive for [sink]; [answers] hears once what it came to. */
    fun receive(
        sink: NwReceiveSink,
        answers: NwWireAnswers,
    )

    /** One more connection to the same peer, not started, from this one's local port when [keepPort]. */
    fun inPlaceOf(keepPort: Boolean): NwReplacement

    /** Runs [then] after [nanos]. */
    fun after(
        nanos: Long,
        then: () -> Unit,
    )

    class Connection(
        override val connection: nw_connection_t,
    ) : NwUdpWire {
        override fun onState(handler: NwStateHandler) =
            nw_udp_set_state_handler(connection) { code, domain, errorCode, _, pathStatus, unsatisfiedReason, _ ->
                handler.changed(code, domain, errorCode, pathStatus, unsatisfiedReason)
            }

        override fun onPath(handler: (Long) -> Unit) = nw_udp_set_path_handler(connection, handler)

        override fun start() = nw_udp_start(connection)

        override fun cancel() = nw_udp_cancel(connection)

        override fun tryAgain() = nw_udp_try_again(connection)

        override fun receive(
            sink: NwReceiveSink,
            answers: NwWireAnswers,
        ) = nw_udp_receive(connection) { content, domain, code ->
            when {
                code != 0 -> answers.refused(this, sink, domain, code)
                content != null -> answers.content(this, sink, content)
                else -> answers.nothing(this, sink)
            }
        }

        override fun inPlaceOf(keepPort: Boolean): NwReplacement {
            val made = nw_udp_create_in_place_of(connection, keepPort) ?: return NwReplacement.None
            return NwReplacement.Made(Connection(made))
        }

        override fun after(
            nanos: Long,
            then: () -> Unit,
        ) = dispatch_after(
            dispatch_time(DISPATCH_TIME_NOW, nanos),
            dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.convert(), 0u),
            then,
        )
    }
}

/** Whether a connection could be made to take another's place. */
internal sealed interface NwReplacement {
    class Made(
        val wire: NwUdpWire,
    ) : NwReplacement

    data object None : NwReplacement
}
