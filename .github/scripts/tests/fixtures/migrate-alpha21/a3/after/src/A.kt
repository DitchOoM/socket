package app

suspend fun a(scope: ConnectionScope, dial: Dial, at: BindTo, config: TransportConfig) {
    connectTcp(dial, TlsConfig.Default, config = config) { }
    scope.connectTcp(dial, TlsConfig.Default, options = options, config = config, onThrow = OnThrow.Cut)
    bindTcp(at, serverTls, config = config, backlog = Backlog.OsDefault) { }
    scope.bindTcp(at, serverTls, config = config, onThrow = OnThrow.Cut, backlog = backlog)
    val one = TcpConnection.connect(dial, TlsConfig.Insecure, config = config)
    val two = TcpListener.bind(at, serverTls, config = config, backlog = backlog)
    connectTcp(dial, tls = TlsConfig.Default) { }
    connectTcp(dial, TlsConfig.Default, config = config) { }
    standalone.connectTcp(to, tls, options, config, onThrow, reach, block) // the internal form with a reach: already the new shape
}

private fun client() = TcpConfig.client(TransportConfig.Default, tls = TlsConfig.Insecure)

suspend fun overATcpConfig(dial: Dial, own: TcpConfig, config: TransportConfig) {
    connectTcp(dial, client()) { }
    connectTcp(dial, own, OnThrow.Cut) { }
    connectTcp(dial, TlsConfig.Default, config = config, onThrow = OnThrow.Cut) { }
}

private fun config(): TransportConfig = TransportConfig.Default

suspend fun sameNameTwice(dial: Dial, tcp: TcpConfig) {
    suspend fun withTcp(config: TcpConfig) = connectTcp(dial, config) { }
    suspend fun withTransport(config: TransportConfig) = connectTcp(dial, TlsConfig.Default, config = config) { }
}

suspend fun withBlockByName(dial: Dial, config: TransportConfig, handler: suspend TcpConnection.() -> Unit) {
    connectTcp(dial, TlsConfig.Default, config = config, block = handler)
    connectTcp(dial, TcpConfig.client(config), block = handler)
}
