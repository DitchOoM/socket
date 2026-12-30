@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Where

/**
 * One accepted connection, before its handler runs: what the `group` of a server's `serve` chooses an owner by, the same for TCP and QUIC. The
 * connection is not handed to the chooser: it belongs to no owner yet.
 */
class ConnectionArrival
    @InternalSocketApi
    constructor(
        /** 0 for the first connection this server accepted, then 1, 2, and so on. */
        val number: Long,
        /** What the connection's facts are named by (`tcp#12`, `quic#12`). */
        val at: Where.Link,
        /** The owner that bound the server: where a connection goes unless `group` says otherwise. */
        val owner: ConnectionScope,
    ) {
        override fun toString(): String = "ConnectionArrival(#$number, $at)"
    }
