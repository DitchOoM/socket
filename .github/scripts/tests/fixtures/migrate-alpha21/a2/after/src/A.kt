package app

import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls

suspend fun a(scope: ConnectionScope, dial: Dial, at: BindTo, config: TransportConfig) {
    scope.connectTcp(dial, ClientTls.Plaintext)
    connectTcp(dial, ClientTls.Plaintext) { read { readString() } }
    connectTcp(to = dial, tls = ClientTls.Plaintext, options = options) { }
    scope.bindTcp(at, ServerTls.Plaintext) { serve { } }
    bindTcp(at, ServerTls.Plaintext, backlog = Backlog.OsDefault) { }
    val one = TcpConnection.connect(dial, ClientTls.Plaintext)
    val two = TcpListener.bind(at, ServerTls.Plaintext)
    val text = "connectTcp(dial)"
    // bindTcp(at)
}
