package com.ditchoom.webtransport.testkit

import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.StreamsTransportContract
import com.ditchoom.io.testkit.contract.StreamsTransportRig
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportStream
import com.ditchoom.webtransport.testkit.contract.WebTransportBidiStreamContract
import com.ditchoom.webtransport.testkit.contract.WebTransportBidiStreamsContract
import com.ditchoom.webtransport.testkit.contract.WebTransportContractRig
import com.ditchoom.webtransport.testkit.contract.WebTransportResettableSendStreamContract
import com.ditchoom.webtransport.testkit.contract.WebTransportSessionContract
import com.ditchoom.webtransport.testkit.contract.WebTransportStoppableReceiveStreamContract
import com.ditchoom.webtransport.testkit.contract.WebTransportUniStreamsContract

/**
 * The WebTransport contracts, run against the real HTTP/3 engine over quiche on the JVM and on Apple: the suites are the ones every
 * engine answers, and the factory is this engine's own loopback server and client.
 */
private class Rigs : ContractFactory<WebTransportContractRig> {
    private val made = ArrayList<Http3WebTransportRig>()

    override suspend fun create(): WebTransportContractRig = Http3WebTransportRig().also { made += it }

    /** Every rig this factory made is closed, awaited, before the test ends. */
    override suspend fun dispose() {
        for (rig in made.toList()) rig.close()
        made.clear()
    }
}

class Http3WebTransportBidiStreamContractTests private constructor(
    private val rigs: Rigs,
) : WebTransportBidiStreamContract(rigs) {
    constructor() : this(Rigs())
}

class Http3WebTransportResettableSendStreamContractTests private constructor(
    private val rigs: Rigs,
) : WebTransportResettableSendStreamContract(rigs) {
    constructor() : this(Rigs())
}

class Http3WebTransportStoppableReceiveStreamContractTests private constructor(
    private val rigs: Rigs,
) : WebTransportStoppableReceiveStreamContract(rigs) {
    constructor() : this(Rigs())
}

class Http3WebTransportBidiStreamsContractTests private constructor(
    private val rigs: Rigs,
) : WebTransportBidiStreamsContract(rigs) {
    constructor() : this(Rigs())
}

class Http3WebTransportUniStreamsContractTests private constructor(
    private val rigs: Rigs,
) : WebTransportUniStreamsContract(rigs) {
    constructor() : this(Rigs())
}

class Http3WebTransportSessionContractTests private constructor(
    private val rigs: Rigs,
) : WebTransportSessionContract(rigs) {
    constructor() : this(Rigs())
}

/** A transport over the streams a server opens in its session. */
class Http3WebTransportStreamsTransportContractTests :
    StreamsTransportContract<WebTransportAppErrorCode, WebTransportStream>({ memory ->
        val rig = Http3WebTransportRig(TransportConfig.Default.withBufferFactory(memory), QuicStreamLimit(1u))
        object : ContractFactory<StreamsTransportRig<WebTransportAppErrorCode, WebTransportStream>> {
            override suspend fun create() = rig.streamsTransport()

            override suspend fun dispose() = rig.close()
        }
    })
