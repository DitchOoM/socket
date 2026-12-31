@file:OptIn(EngineApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.BidiStreams
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.StreamsTransport
import com.ditchoom.io.testkit.contract.BidiConnection
import com.ditchoom.io.testkit.contract.BidiPair
import com.ditchoom.io.testkit.contract.BidiStreamContract
import com.ditchoom.io.testkit.contract.BidiStreamsContract
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.EarlyBidiConnection
import com.ditchoom.io.testkit.contract.EarlyBidiStreamsContract
import com.ditchoom.io.testkit.contract.EarlyUniConnection
import com.ditchoom.io.testkit.contract.EarlyUniStreamsContract
import com.ditchoom.io.testkit.contract.PairClose
import com.ditchoom.io.testkit.contract.ResettablePair
import com.ditchoom.io.testkit.contract.ResettableSendStreamContract
import com.ditchoom.io.testkit.contract.StoppablePair
import com.ditchoom.io.testkit.contract.StoppableReceiveStreamContract
import com.ditchoom.io.testkit.contract.StreamsTransportContract
import com.ditchoom.io.testkit.contract.StreamsTransportRig
import com.ditchoom.io.testkit.contract.UniConnection
import com.ditchoom.io.testkit.contract.UniStreamsContract
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel

/** The in-memory stream is held to the same rules as every engine's: it is what the others are compared with. */
class MemoryBidiStreamContractTests :
    BidiStreamContract(
        ContractFactory {
            val (left, right) = memoryStreamPair()
            BidiPair(left, right, PairClose({ left.closeWrite() }, { left.reset(MemoryStreamCode(1)) }))
        },
    )

class MemoryResettableSendStreamContractTests :
    ResettableSendStreamContract<MemoryStreamCode, MemoryStream>(
        ContractFactory {
            val (left, right) = memoryStreamPair()
            ResettablePair(left, right, ::MemoryStreamCode)
        },
    )

class MemoryStoppableReceiveStreamContractTests :
    StoppableReceiveStreamContract<MemoryStreamCode, MemoryStream>(
        ContractFactory {
            val (left, right) = memoryStreamPair()
            StoppablePair(left, right, ::MemoryStreamCode)
        },
    )

class MemoryBidiStreamsContractTests :
    BidiStreamsContract<MemoryStream>(
        ContractFactory {
            val connection = MemoryConnection()
            BidiConnection(connection.local, connection.remote, connection::completeHandshake, connection::closedByLocal)
        },
    )

class MemoryUniStreamsContractTests :
    UniStreamsContract<MemorySendStream, MemoryReceiveStream>(
        ContractFactory {
            val connection = MemoryConnection()
            UniConnection(connection.local, connection.remote, connection::completeHandshake, connection::closedByLocal)
        },
    )

class MemoryEarlyBidiStreamsContractTests :
    EarlyBidiStreamsContract<MemoryStream>(
        ContractFactory {
            val connection = MemoryConnection()
            EarlyBidiConnection(
                BidiConnection(connection.local, connection.remote, connection::completeHandshake, connection::closedByLocal),
                connection.remote::acceptEachEarly,
            )
        },
    )

class MemoryEarlyUniStreamsContractTests :
    EarlyUniStreamsContract<MemorySendStream, MemoryReceiveStream>(
        ContractFactory {
            val connection = MemoryConnection()
            EarlyUniConnection(
                UniConnection(connection.local, connection.remote, connection::completeHandshake, connection::closedByLocal),
                connection.remote::acceptUniEachEarly,
            )
        },
    )

/** The one adapter over any connection's streams, on streams in memory: QUIC's and WebTransport's run the same rules. */
class MemoryStreamsTransportContractTests :
    StreamsTransportContract<MemoryStreamCode, MemoryStream>({ memory ->
        ContractFactory {
            val connection = MemoryConnection()
            connection.completeHandshake()
            val room = StreamRoom()
            StreamsTransportRig(
                MemoryStreamsTransport(room.opening(connection.remote), memory),
                room.accepting(connection.local),
                ::MemoryStreamCode,
                // The end that closes is [MemoryConnection.local]: the peer here.
                peerCloses = {
                    connection.closedByLocal()
                    room.connectionEnded()
                },
            )
        }
    })

private class MemoryStreamsTransport(
    streams: BidiStreams<MemoryStream>,
    override val memory: BufferFactory,
) : StreamsTransport<MemoryStreamCode, MemoryStream>(streams, StandsStill) {
    override fun codeOf(code: EndCode): MemoryStreamCode =
        when (code) {
            EndCode.None -> MemoryStreamCode(0)
            is WireCode -> MemoryStreamCode(code.wire)
        }
}

/** The contract's machines name no deadline, so no time has to pass. */
private object StandsStill : Clock {
    override fun now(): Nanos = Nanos(0)

    override suspend fun sleepUntil(time: Nanos) = awaitCancellation()
}

/** The peer allows one stream at a time: an open takes the place, or waits for it, and the end of the accepted stream's block gives it back. */
private class StreamRoom {
    /** A place on its way to an open that was cancelled goes back. */
    private val places: Channel<Unit> = Channel(capacity = 1, onUndeliveredElement = { free() })

    init {
        free()
    }

    private fun free() {
        places.trySend(Unit)
    }

    fun connectionEnded() {
        places.close()
    }

    fun opening(streams: BidiStreams<MemoryStream>): BidiStreams<MemoryStream> =
        object : BidiStreams<MemoryStream> by streams {
            override suspend fun open(wait: Deadline): Outcome<MemoryStream, StreamNotOpened> {
                // Closed: the connection ended, which the open itself says.
                places.receiveCatching().let { }
                return streams.open(wait)
            }
        }

    fun accepting(streams: BidiStreams<MemoryStream>): BidiStreams<MemoryStream> =
        object : BidiStreams<MemoryStream> by streams {
            override suspend fun acceptEach(each: suspend (MemoryStream) -> Unit): End =
                streams.acceptEach {
                    try {
                        each(it)
                    } finally {
                        free()
                    }
                }
        }
}
