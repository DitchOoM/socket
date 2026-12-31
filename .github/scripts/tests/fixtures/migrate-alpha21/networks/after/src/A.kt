package app

import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.testkit.net.bind
import com.ditchoom.testkit.net.connect
import com.ditchoom.testkit.net.transport

suspend fun b(net: FakeNetwork, dial: Dial, at: BindTo, config: TransportConfig) {
    net.connect(dial, ClientTls.Plaintext, config = config)
    net.bind(at, ServerTls.Plaintext, config = config, backlog = backlog)
    val t = net.transport(dial, TlsConfig.Default, config = config)
    TcpConnection
        .connect(dial, ClientTls.Plaintext, config = config)
    sessions.connect(dial, config)
}
