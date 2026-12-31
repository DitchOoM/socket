package app

fun a(dial: Dial, config: TransportConfig) {
    val one = TcpConnection.transport(dial, config)
    val two = TcpConnection.transport(dial, config, TlsConfig.Default)
    val three = TcpConnection.Companion.transport(dial, config, ClientTls.Plaintext, options)
    val four = TcpConnection.transport(dial, TlsConfig.Default, config = config)
    val other = socket.transport(dial, config)
    val five = TcpConnection.transport(dial, config, if (plain) ClientTls.Plaintext else tlsOf(host))
}
