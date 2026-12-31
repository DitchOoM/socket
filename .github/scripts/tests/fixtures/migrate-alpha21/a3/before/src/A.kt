package app

suspend fun a(scope: ConnectionScope, dial: Dial, at: BindTo, config: TransportConfig) {
    connectTcp(dial, config, tls = TlsConfig.Default) { }
    scope.connectTcp(dial, config, OnThrow.Cut, TlsConfig.Default, options)
    bindTcp(at, config, Backlog.OsDefault, tls = serverTls) { }
    scope.bindTcp(at, config, backlog, OnThrow.Cut, serverTls)
    val one = TcpConnection.connect(dial, config, tls = TlsConfig.Insecure)
    val two = TcpListener.bind(at, config, backlog, serverTls)
    connectTcp(dial, tls = TlsConfig.Default) { }
    connectTcp(dial, TlsConfig.Default, config = config) { }
    standalone.connectTcp(to, tls, options, config, onThrow, reach, block) // the internal form with a reach: already the new shape
}

private fun client() = TcpConfig.client(TransportConfig.Default, tls = TlsConfig.Insecure)

suspend fun overATcpConfig(dial: Dial, own: TcpConfig, config: TransportConfig) {
    connectTcp(dial, client()) { }
    connectTcp(dial, own, OnThrow.Cut) { }
    connectTcp(dial, config, OnThrow.Cut, TlsConfig.Default) { }
}

private fun config(): TransportConfig = TransportConfig.Default

suspend fun sameNameTwice(dial: Dial, tcp: TcpConfig) {
    suspend fun withTcp(config: TcpConfig) = connectTcp(dial, config) { }
    suspend fun withTransport(config: TransportConfig) = connectTcp(dial, config, tls = TlsConfig.Default) { }
}

suspend fun withBlockByName(dial: Dial, config: TransportConfig, handler: suspend TcpConnection.() -> Unit) {
    connectTcp(dial, config, tls = TlsConfig.Default, block = handler)
    connectTcp(dial, TcpConfig.client(config), block = handler)
}
