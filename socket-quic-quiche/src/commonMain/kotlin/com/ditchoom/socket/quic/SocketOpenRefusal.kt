package com.ditchoom.socket.quic

/** Whether a throwable is the platform refusing to open or bind a socket, which an entry point answers as a value. */
internal sealed interface SocketOpenRefusal {
    /** A refusal, read as the [fault] a caller sees. */
    class Refused(
        val fault: QuicSocketFault,
    ) : SocketOpenRefusal

    data object NotARefusal : SocketOpenRefusal
}

/**
 * [thrown] read as a socket open refusal: qnet's [NativeSocketRefusal] everywhere, and on the JVM the JDK's own
 * `SocketException` (a `BindException` for a port in use, say) from a stack that opens its socket through the JDK.
 */
internal fun socketOpenRefusalOf(thrown: Throwable): SocketOpenRefusal =
    if (thrown is NativeSocketRefusal || platformRefusesOpen(thrown)) SocketOpenRefusal.Refused(openFaultOf(thrown)) else SocketOpenRefusal.NotARefusal

/** [thrown], a refused open, as the fault a caller reads. */
internal fun openFaultOf(thrown: Throwable): QuicSocketFault = QuicSocketFault.OpenRefused(thrown)

/** Whether [thrown] is the platform's own socket refusal, beyond qnet's. */
internal expect fun platformRefusesOpen(thrown: Throwable): Boolean
