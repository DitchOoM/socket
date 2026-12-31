package app

suspend fun a(scope: ConnectionScope, dial: Dial, at: BindTo, config: TransportConfig) {
    scope.connectTcp(dial)
    connectTcp(dial) { read { readString() } }
    connectTcp(to = dial, options = options) { }
    scope.bindTcp(at) { serve { } }
    bindTcp(at, backlog = Backlog.OsDefault) { }
    val one = TcpConnection.connect(dial)
    val two = TcpListener.bind(at)
    val text = "connectTcp(dial)"
    // bindTcp(at)
}
