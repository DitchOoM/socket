package com.ditchoom.tcp

import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi

/**
 * Where a connect and a bind get their sockets, in place of the operating system: a [Reach.Through] sets one.
 * A test's network (`:testkit`'s `FakeNetwork`) answers with sockets whose peers are other sockets in the same
 * process, so an app's client and server run together with no real sockets. Only the opens of `:testkit` read it.
 */
@InternalSocketApi
interface SocketNetwork {
    /** The socket a connect with [config] opens, not yet connected. */
    fun allocateClient(config: TcpConfig): TcpClientConnection

    /** The server a bind with [config] binds, not yet bound. */
    fun allocateServer(config: TcpConfig): PlatformTcpListener

    /** What the facts of a config using this network show, given what [chosen] it had: a real network keeps it, a simulation shows everything. */
    @ExperimentalSansIoApi
    fun disclosure(chosen: Disclosure): Disclosure = chosen
}
