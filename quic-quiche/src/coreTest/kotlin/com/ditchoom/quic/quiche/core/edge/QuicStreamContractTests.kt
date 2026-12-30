package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.testkit.contract.BidiPair
import com.ditchoom.io.testkit.contract.BidiStreamContract
import com.ditchoom.io.testkit.contract.BidiStreamsContract
import com.ditchoom.io.testkit.contract.BufferKindsContract
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.EarlyBidiStreamsContract
import com.ditchoom.io.testkit.contract.EarlyUniStreamsContract
import com.ditchoom.io.testkit.contract.ResettableSendStreamContract
import com.ditchoom.io.testkit.contract.StoppableReceiveStreamContract
import com.ditchoom.io.testkit.contract.StreamsTransportContract
import com.ditchoom.io.testkit.contract.StreamsTransportRig
import com.ditchoom.io.testkit.contract.UniStreamsContract
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.quicBufferFactory
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import kotlin.test.AfterTest

/**
 * The io stream contracts (O2), run against the real quiche engine on every platform this module's core tests run on: the
 * suites are the ones every engine answers, and the factory is this engine's own pair of loopback connections.
 */
private val rigs = ArrayList<QuicStreamContractRig>()

private fun rig(): QuicStreamContractRig = QuicStreamContractRig().also { rigs += it }

private fun closeRigs() {
    recordedBlocking { for (rig in rigs.toList()) rig.close() }
    rigs.clear()
}

class QuicheBidiStreamContractTests : BidiStreamContract(ContractFactory { rig().bidiPair() }) {
    @AfterTest
    fun close() = closeRigs()
}

class QuicheResettableSendStreamContractTests :
    ResettableSendStreamContract<QuicAppErrorCode, QuicStream>(ContractFactory { rig().resettablePair() }) {
    @AfterTest
    fun close() = closeRigs()
}

class QuicheStoppableReceiveStreamContractTests :
    StoppableReceiveStreamContract<QuicAppErrorCode, QuicStream>(ContractFactory { rig().stoppablePair() }) {
    @AfterTest
    fun close() = closeRigs()
}

class QuicheBidiStreamsContractTests :
    BidiStreamsContract<QuicStream>(
        ContractFactory {
            val rig = rig()
            rig.bidiConnection(rig.early())
        },
    ) {
    @AfterTest
    fun close() = closeRigs()
}

class QuicheUniStreamsContractTests :
    UniStreamsContract<QuicSendStream, QuicReceiveStream>(
        ContractFactory {
            val rig = rig()
            rig.uniConnection(rig.early())
        },
    ) {
    @AfterTest
    fun close() = closeRigs()
}

class QuicheEarlyBidiStreamsContractTests :
    EarlyBidiStreamsContract<QuicStream>(
        ContractFactory {
            val rig = rig()
            rig.bidiConnection(rig.early())
        },
    ) {
    @AfterTest
    fun close() = closeRigs()
}

class QuicheEarlyUniStreamsContractTests :
    EarlyUniStreamsContract<QuicSendStream, QuicReceiveStream>(
        ContractFactory {
            val rig = rig()
            rig.uniConnection(rig.early())
        },
    ) {
    @AfterTest
    fun close() = closeRigs()
}

/** A QUIC stream carries any buffer, on whatever memory its connection is given. */
class QuicheBufferKindsContractTests :
    BufferKindsContract({ memory ->
        val config = TransportConfig.Default.withBufferFactory(memory)
        val rig = QuicStreamContractRig({ config.quicBufferFactory() }, { config })
        object : ContractFactory<BidiPair> {
            override suspend fun create(): BidiPair = rig.bidiPair()

            override suspend fun dispose() = rig.close()
        }
    })

/** A transport over QUIC's streams, on the link the connection makes of its own ([com.ditchoom.quic.QuicLinkedStream]). */
class QuicheStreamsTransportContractTests :
    StreamsTransportContract<QuicAppErrorCode, QuicStream>({ transportRigs(it) { connection -> connection } })

/** The same over the calls of a stream, as on a connection that makes no link of its own: the one link every other carrier has. */
class QuicheStreamsTransportOverCallsContractTests :
    StreamsTransportContract<QuicAppErrorCode, QuicStream>({ transportRigs(it, ::CallsOnly) })

private fun transportRigs(
    memory: BufferFactory,
    through: (QuicConnection) -> QuicConnection,
): ContractFactory<StreamsTransportRig<QuicAppErrorCode, QuicStream>> {
    val config = TransportConfig.Default.withBufferFactory(memory)
    val rig = QuicStreamContractRig({ config.quicBufferFactory() }, { config })
    return object : ContractFactory<StreamsTransportRig<QuicAppErrorCode, QuicStream>> {
        override suspend fun create() = rig.streamsTransport(through)

        override suspend fun dispose() = rig.close()
    }
}

/** [inner], whose streams make no link of their own. */
private class CallsOnly(
    private val inner: QuicConnection,
) : QuicConnection by inner {
    override suspend fun open(wait: Deadline): StreamOpen<QuicStream> =
        when (val opened = inner.open(wait)) {
            is StreamOpen.Opened -> StreamOpen.Opened(object : QuicStream by opened.stream {})
            is StreamNotOpened -> opened
        }
}
