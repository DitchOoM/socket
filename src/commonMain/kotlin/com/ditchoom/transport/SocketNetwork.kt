package com.ditchoom.transport

import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi

/**
 * Where a connect and a bind get their sockets, in place of the operating system: [TransportConfig.withNetwork] sets one.
 * A test's network (`:testkit`'s `FakeNetwork`) answers with sockets whose peers are other sockets in the same
 * process, so an app's client and server run together with no real sockets. Only [ClientSocket.Companion.connect],
 * [ServerSocket.Companion.bind] and [ClientSocket.Companion.transport] read it.
 */
interface SocketNetwork {
    /** The socket a connect with [config] opens, not yet connected. */
    fun allocateClient(config: TransportConfig): ClientToServerSocket

    /** The server a bind with [config] binds, not yet bound. */
    fun allocateServer(config: TransportConfig): ServerSocket

    /** What the facts of a config using this network show, given what [chosen] it had: a real network keeps it, a simulation shows everything. */
    @ExperimentalSansIoApi
    fun disclosure(chosen: Disclosure): Disclosure = chosen
}
