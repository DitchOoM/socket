package app

import com.ditchoom.testkit.net.bind
import com.ditchoom.testkit.net.connect
import com.ditchoom.testkit.net.transport

suspend fun b(net: FakeNetwork, dial: Dial, at: BindTo, config: TransportConfig) {
    net.connect(dial, config)
    net.bind(at, config, backlog)
    val t = net.transport(dial, config, TlsConfig.Default)
    TcpConnection
        .connect(dial, config)
    sessions.connect(dial, config)
}
