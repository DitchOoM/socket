package com.ditchoom.tcp

/**
 * The TLS a connect completes before it answers: a [TlsConfig], or [Plaintext], which an app writes out. It is the second argument of
 * `connectTcp` and `TcpConnection.transport`, and has no default: clear text is never what a forgotten argument means.
 */
sealed interface ClientTls {
    /** No TLS: the connection carries its bytes as they are. */
    data object Plaintext : ClientTls
}

/**
 * The TLS a server completes with every connection it accepts: a [TlsServerConfig], or [Plaintext], which an app writes out. It is the
 * second argument of `bindTcp`, and has no default.
 */
sealed interface ServerTls {
    /** No TLS: accepted connections carry their bytes as they are. */
    data object Plaintext : ServerTls
}
