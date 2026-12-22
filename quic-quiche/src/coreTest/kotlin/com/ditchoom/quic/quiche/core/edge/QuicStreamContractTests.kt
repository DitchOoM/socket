package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.testkit.contract.BidiPair
import com.ditchoom.io.testkit.contract.BidiStreamContract
import com.ditchoom.io.testkit.contract.BidiStreamsContract
import com.ditchoom.io.testkit.contract.BufferKindsContract
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.EarlyBidiStreamsContract
import com.ditchoom.io.testkit.contract.EarlyUniStreamsContract
import com.ditchoom.io.testkit.contract.ResettableSendStreamContract
import com.ditchoom.io.testkit.contract.StoppableReceiveStreamContract
import com.ditchoom.io.testkit.contract.UniStreamsContract
import com.ditchoom.quic.QuicAppErrorCode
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
