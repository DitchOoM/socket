package com.ditchoom.tcp

/**
 * The TLS a connect completes before it answers: [Plaintext] (the default), or a [TlsConfig]. Passed as `tls` to `connectTcp`
 * and `TcpConnection.transport`.
 */
sealed interface ClientTls {
    /** No TLS: the connection carries its bytes as they are. */
    data object Plaintext : ClientTls
}

/**
 * The TLS a server completes with every connection it accepts: [Plaintext] (the default), or a [TlsServerConfig]. Passed as
 * `tls` to `bindTcp`.
 */
sealed interface ServerTls {
    /** No TLS: accepted connections carry their bytes as they are. */
    data object Plaintext : ServerTls
}
