package com.ditchoom.webtransport.testkit

import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.webtransport.testkit.contract.WebTransportBidiStreamContract
import com.ditchoom.webtransport.testkit.contract.WebTransportBidiStreamsContract
import com.ditchoom.webtransport.testkit.contract.WebTransportResettableSendStreamContract
import com.ditchoom.webtransport.testkit.contract.WebTransportSessionContract
import com.ditchoom.webtransport.testkit.contract.WebTransportStoppableReceiveStreamContract
import com.ditchoom.webtransport.testkit.contract.WebTransportUniStreamsContract
import kotlin.test.AfterTest

/**
 * The WebTransport contracts, run against the real HTTP/3 engine over quiche on the JVM and on Apple: the suites are the ones every
 * engine answers, and the factory is this engine's own loopback server and client.
 */
private class Rigs {
    private val made = ArrayList<Http3WebTransportRig>()

    val factory = ContractFactory { Http3WebTransportRig().also { made += it } }

    fun closeAll() {
        recordedBlocking { for (rig in made.toList()) rig.close() }
        made.clear()
    }
}

class Http3WebTransportBidiStreamContractTests private constructor(
    private val rigs: Rigs,
) : WebTransportBidiStreamContract(rigs.factory) {
    constructor() : this(Rigs())

    @AfterTest
    fun close() = rigs.closeAll()
}

class Http3WebTransportResettableSendStreamContractTests private constructor(
    private val rigs: Rigs,
) : WebTransportResettableSendStreamContract(rigs.factory) {
    constructor() : this(Rigs())

    @AfterTest
    fun close() = rigs.closeAll()
}

class Http3WebTransportStoppableReceiveStreamContractTests private constructor(
    private val rigs: Rigs,
) : WebTransportStoppableReceiveStreamContract(rigs.factory) {
    constructor() : this(Rigs())

    @AfterTest
    fun close() = rigs.closeAll()
}

class Http3WebTransportBidiStreamsContractTests private constructor(
    private val rigs: Rigs,
) : WebTransportBidiStreamsContract(rigs.factory) {
    constructor() : this(Rigs())

    @AfterTest
    fun close() = rigs.closeAll()
}

class Http3WebTransportUniStreamsContractTests private constructor(
    private val rigs: Rigs,
) : WebTransportUniStreamsContract(rigs.factory) {
    constructor() : this(Rigs())

    @AfterTest
    fun close() = rigs.closeAll()
}

class Http3WebTransportSessionContractTests private constructor(
    private val rigs: Rigs,
) : WebTransportSessionContract(rigs.factory) {
    constructor() : this(Rigs())

    @AfterTest
    fun close() = rigs.closeAll()
}
