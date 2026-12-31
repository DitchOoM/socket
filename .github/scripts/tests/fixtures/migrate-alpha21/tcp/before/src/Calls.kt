package app

import com.ditchoom.tcp.connectTcp
import com.ditchoom.tcp.bindTcp

suspend fun calls(scope: ConnectionScope, dial: Dial, config: TransportConfig, at: BindTo) {
    connectTcp(dial) { read { readString() } }
    scope.connectTcp(dial, config)
    scope.connectTcp(dial, config, OnThrow.Cut, TlsConfig.Default, options)
    connectTcp(dial, tls = TlsConfig.Default) { }
    connectTcp(dial, config, tls = TlsConfig.Default) { }
    connectTcp(to = dial) { }
    bindTcp(at) { serve { } }
    bindTcp(at, config, Backlog.OsDefault, tls = ServerTls.Plaintext) { }
    scope.bindTcp(
        at,
        config,
        backlog,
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
