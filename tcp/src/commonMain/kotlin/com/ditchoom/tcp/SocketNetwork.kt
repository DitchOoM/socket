package com.ditchoom.tcp

import com.ditchoom.io.Clocks
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworksHere
import kotlinx.coroutines.CoroutineDispatcher

/**
 * Where a connect and a bind get their sockets, in place of the operating system: a [Reach.Through] sets one.
 * A test's network (`:testkit`'s `FakeNetwork`) answers with sockets whose peers are other sockets in the same
 * process, so an app's client and server run together with no real sockets. Only the opens of `:testkit` read it.
 */
@OptIn(com.ditchoom.io.InternalIoApi::class)
@InternalSocketApi
interface SocketNetwork {
    /** The socket a connect with [config] opens, not yet connected, which goes out by [route]. */
    fun allocateClient(
        config: TcpConfig,
        route: DialRoute,
    ): TcpClientConnection

    /** The networks [allocateClient] can put a socket on, asked anew for each dial that may not use all of them. */
    fun networksHere(): NetworksHere = NetworksHere.CannotChoose

    /** The server a bind with [config] binds, not yet bound. */
    fun allocateServer(config: TcpConfig): PlatformTcpListener

    /** What the facts of a config using this network show, given what [chosen] it had: a real network keeps it, a simulation shows everything. */
    @ExperimentalSansIoApi
    fun disclosure(chosen: Disclosure): Disclosure = chosen

    /** The time everything made through this network runs on: the process's, or a simulation's ([NetworkTime.Simulated]). */
    fun time(): NetworkTime = NetworkTime.Process
}

/** Whose time and threads a [SocketNetwork]'s sockets, owners and clients run on. */
@InternalSocketApi
sealed interface NetworkTime {
    /** The process's clocks and threads: what a config without a simulated network has. */
    data object Process : NetworkTime

    /** A test's virtual [clocks], and the [dispatcher] its test steps: the deadlines of a socket pass when the test advances them, and nobody waits. */
    @Value
    class Simulated(
        val clocks: Clocks,
        val dispatcher: CoroutineDispatcher,
    ) : NetworkTime
}
