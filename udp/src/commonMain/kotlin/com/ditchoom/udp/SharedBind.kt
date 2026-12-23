package com.ditchoom.udp

/**
 * [bind]s a socket to [port] and [share]s the port with others: before the bind for a port that was named, as every socket on it must, and
 * after it for one the system picks (zero). Linux takes a port that a sharing socket holds for free when the socket that asks for any port
 * shares too, and a datagram to this host then goes to one of the two.
 */
internal inline fun bindShared(
    port: Int,
    share: () -> Unit,
    bind: () -> Unit,
) {
    if (port == 0) {
        bind()
        share()
    } else {
        share()
        bind()
    }
}
