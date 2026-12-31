package app

suspend fun a(dial: Dial, config: TransportConfig) {
    connectTcp(dial, config = config) { }
    connectTcp(dial) { }
    connectTcp(dial, tls = TlsConfig.Default) { }
    connectTcp(dial, config = config, onThrow = OnThrow.Cut, tls = TlsConfig.Default)
    bindTcp(at, config = config, backlog = Backlog.OsDefault)
}
