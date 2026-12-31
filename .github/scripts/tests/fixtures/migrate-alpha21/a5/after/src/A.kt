package app

import com.ditchoom.tcp.ClientTls

fun a(dial: Dial, config: TransportConfig) {
    val one = TcpConnection.transport(dial, ClientTls.Plaintext, config = config)
    val two = TcpConnection.transport(dial, TlsConfig.Default, config = config)
    val three = TcpConnection.Companion.transport(dial, ClientTls.Plaintext, options = options, config = config)
    val four = TcpConnection.transport(dial, TlsConfig.Default, config = config)
    val other = socket.transport(dial, config)
    val five = TcpConnection.transport(dial, if (plain) ClientTls.Plaintext else tlsOf(host), config = config)
}
