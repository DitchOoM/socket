package app

import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.connectTcp
import com.ditchoom.tcp.bindTcp

suspend fun calls(scope: ConnectionScope, dial: Dial, config: TransportConfig, at: BindTo) {
    connectTcp(dial, ClientTls.Plaintext) { read { readString() } }
    scope.connectTcp(dial, ClientTls.Plaintext, config = config)
    scope.connectTcp(dial, TlsConfig.Default, options = options, config = config, onThrow = OnThrow.Cut)
    connectTcp(dial, tls = TlsConfig.Default) { }
    connectTcp(dial, TlsConfig.Default, config = config) { }
    connectTcp(to = dial, tls = ClientTls.Plaintext) { }
    bindTcp(at, ServerTls.Plaintext) { serve { } }
    bindTcp(at, ServerTls.Plaintext, config = config, backlog = Backlog.OsDefault) { }
    scope.bindTcp(
        at,
        ServerTls.Plaintext,
        config = config,
        backlog = backlog,
    ) {
        serve { }
    }
    connectTcp(dial, ClientTls.Plaintext, config = config) { }
    connectTcp(dial, tlsOf(host)) { }
    connectTcp(dial, mystery) { }
    val text = "connectTcp(dial, config)"
    // connectTcp(dial)
}

suspend fun ConnectionScope.connectTcp(
    to: Dial,
    config: TransportConfig = this.config,
): Outcome<Int> = TODO()
