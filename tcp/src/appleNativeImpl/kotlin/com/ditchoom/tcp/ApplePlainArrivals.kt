package com.ditchoom.tcp

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import com.ditchoom.tcp.nwhelpers.nw_helper_remote_port
import com.ditchoom.tcp.nwhelpers.nw_helper_set_state_handler
import com.ditchoom.tcp.nwhelpers.nw_helper_start
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.acceptEnd
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.channels.Channel
import platform.Network.nw_connection_t
import kotlin.concurrent.AtomicReference

/**
 * The connections a plain listener was given, until each is ready and handed to the server's collector. One that fails before that reaches no
 * handler: the observer is told [AcceptFailed], and the listener goes on. A peer that reset before Network.framework had accepted it is not
 * among them: the system drops such a connection and tells nobody.
 */
@OptIn(ExperimentalForeignApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)
internal class ApplePlainArrivals(
    private val config: TcpConfig,
    private val trace: NwStateTrace,
    private val serverPort: () -> Int,
) {
    /** Whose a connection is. */
    private enum class Standing { Arriving, HandedOut, Refused }

    /** Starts [conn]; on Network.framework's thread. */
    fun accept(
        conn: nw_connection_t,
        channel: Channel<NWSocketWrapper>,
    ) {
        val remote = nw_helper_remote_port(conn)
        val arrival = "connection from remote port $remote"
        trace.mark("$arrival arrived")
        // NW calls this on a concurrent queue. Once the connection is handed out, the socket owns
        // it: cancelling it here when the peer resets made the socket's pending read report
        // ECANCELED, as if this side had closed, instead of the peer's ECONNRESET.
        val standing = AtomicReference(Standing.Arriving)
        val release = NwConnectionRelease(conn)
        nw_helper_set_state_handler(conn) { state, errorDomain, errorCode, errorDesc, nwEntryNs ->
            trace.connectionState(arrival, state, errorDomain, errorCode, errorDesc, nwEntryNs.toLong())
            when (state) {
                3 -> { // ready
                    if (standing.compareAndSet(Standing.Arriving, Standing.HandedOut)) {
                        val clientSocket = NWSocketWrapper(config.forAccepted())
                        clientSocket.adopt(conn, release)
                        clientSocket.connectionReady = true
                        channel.handOut(clientSocket)
                    }
                }
                1, 4 -> { // waiting or failed
                    fun failure(during: SocketOperation) =
                        NWSocketWrapper.mapSocketException(errorDomain, errorDesc, WhileDialing.Not(during), errorCode)
                    if (standing.compareAndSet(Standing.Arriving, Standing.Refused)) {
                        release.cancelGracefully()
                        val why = acceptEnd(failure(SocketOperation.Accept))
                        config.watch.tell { AcceptFailed(remote, why, Where.Server(serverPort())) }
                    } else if (state == 4 && standing.value == Standing.HandedOut) {
                        release.failed(failure(SocketOperation.Write))
                    }
                }
            }
        }
        nw_helper_start(conn)
    }
}
