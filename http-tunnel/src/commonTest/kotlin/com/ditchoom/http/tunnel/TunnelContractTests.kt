package com.ditchoom.http.tunnel

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.http.tunnel.testkit.Http1TunnelRigs
import com.ditchoom.http.tunnel.testkit.Http2TunnelRigs
import com.ditchoom.http.tunnel.testkit.TunnelContract
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig

/** The tunnel suite on HTTP/1.1: an Upgrade answered 101 (RFC 9110 section 7.8). */
class Http1TunnelContractTests : TunnelContract(Http1TunnelRigs())

/** The tunnel suite on HTTP/2: an extended CONNECT answered 200 (RFC 8441 section 4). */
class Http2TunnelContractTests : TunnelContract(Http2TunnelRigs()) {
    /** Eight of the peer's windows (64 KiB): the scripted peer reads frame by frame, which Node does slowly. */
    override val longMessage: ByteCount get() = 512.KiB
}

/** The tunnel suite on HTTP/2 against OUR server: an extended CONNECT accepted by `acceptTunnel` on a loopback listener. */
class Http2ServedTunnelContractTests :
    TunnelContract(
        com.ditchoom.http.tunnel.testkit
            .ServedTunnelRigs(config = { TransportConfig.Default.leaked() }),
    )
