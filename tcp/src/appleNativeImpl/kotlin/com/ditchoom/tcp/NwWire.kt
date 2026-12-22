package com.ditchoom.tcp

import com.ditchoom.tcp.nwhelpers.nw_helper_cancel
import com.ditchoom.tcp.nwhelpers.nw_helper_force_cancel
import com.ditchoom.tcp.nwhelpers.nw_helper_send_nothing
import com.ditchoom.tcp.nwhelpers.nw_helper_send_tcp_final
import com.ditchoom.tcp.nwhelpers.nw_helper_tcp_receive
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Network.nw_connection_t

/** Network.framework's answer to a send that carries no bytes. */
internal enum class NwAnswer { Taken, Refused }

/** What one receive of a drain met: bytes, now dropped, or the peer's end or an error. */
internal enum class NwDropped { Bytes, End }

/** What the end of one connection asks of Network.framework. The answers come on the connection's queue, in any thread. */
internal interface NwWire {
    /** Asks the connection to close: under TLS it sends the close_notify, then the FIN. */
    fun cancel()

    /** Ends the connection now. What Network.framework still holds is dropped. */
    fun forceCancel()

    /** Ends our direction after everything sent: a FIN on plain TCP; under TLS nothing reaches the peer. */
    fun sendFinal(answered: (NwAnswer) -> Unit)

    /**
     * A send without bytes, behind everything sent. It puts nothing on the wire, and Network.framework answers it only once the TLS
     * records of the sends before it have left for the socket, which the answers of those sends do not say.
     */
    fun sendNothing(answered: (NwAnswer) -> Unit)

    /** One receive whose bytes are dropped. */
    fun receiveAndDrop(met: (NwDropped) -> Unit)

    @OptIn(ExperimentalForeignApi::class)
    class Connection(
        private val connection: nw_connection_t,
    ) : NwWire {
        override fun cancel() = nw_helper_cancel(connection)

        override fun forceCancel() = nw_helper_force_cancel(connection)

        override fun sendFinal(answered: (NwAnswer) -> Unit) =
            nw_helper_send_tcp_final(connection) { domain, _, _ -> answered(answerOf(domain)) }

        override fun sendNothing(answered: (NwAnswer) -> Unit) =
            nw_helper_send_nothing(connection) { domain, _, _ -> answered(answerOf(domain)) }

        override fun receiveAndDrop(met: (NwDropped) -> Unit) =
            nw_helper_tcp_receive(connection, 1u, DROP_RECEIVE_BYTES) { _, isComplete, errorDomain, _, _ ->
                met(if (errorDomain != 0 || isComplete?.boolValue == true) NwDropped.End else NwDropped.Bytes)
            }

        private fun answerOf(domain: Int) = if (domain == 0) NwAnswer.Taken else NwAnswer.Refused
    }

    /** No connection: nothing to end and nobody to answer. */
    object None : NwWire {
        override fun cancel() = Unit

        override fun forceCancel() = Unit

        override fun sendFinal(answered: (NwAnswer) -> Unit) = answered(NwAnswer.Refused)

        override fun sendNothing(answered: (NwAnswer) -> Unit) = answered(NwAnswer.Refused)

        override fun receiveAndDrop(met: (NwDropped) -> Unit) = met(NwDropped.End)
    }

    private companion object {
        /** What one dropped receive may take. */
        const val DROP_RECEIVE_BYTES = 16u * 1024u
    }
}
