package com.ditchoom.udp

/** When a socket shares a port that the system picks for it (zero), as its system takes it. */
internal enum class PickedPort {
    /**
     * After the bind. Linux takes a port that a sharing socket holds for free when the socket that asks for any port shares too, and a
     * datagram to this host then goes to one of the two.
     */
    SharedOnceBound,

    /** Before the bind, as a named one: on Windows a port stays with its first socket alone unless that one shared before it was bound. */
    SharedBeforeTheBind,
}

/**
 * [bind]s a socket to [port] and [share]s the port with others: before the bind for a port that was named, as every socket on it must, and
 * for one the system picks (zero) when [picked] says.
 */
internal inline fun bindShared(
    port: Int,
    picked: PickedPort,
    share: () -> Unit,
    bind: () -> Unit,
) {
    if (port == 0 && picked == PickedPort.SharedOnceBound) {
        bind()
        share()
    } else {
        share()
        bind()
    }
}
