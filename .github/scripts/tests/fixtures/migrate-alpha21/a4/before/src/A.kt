package app

suspend fun a(dial: Dial, config: TransportConfig) {
    connectTcp(dial, config) { }
    connectTcp(dial) { }
    connectTcp(dial, tls = TlsConfig.Default) { }
    connectTcp(dial, config, OnThrow.Cut, TlsConfig.Default)
    bindTcp(at, config, Backlog.OsDefault)
}
