package com.ditchoom.io.testkit

import com.ditchoom.io.testkit.contract.BidiConnection
import com.ditchoom.io.testkit.contract.BidiPair
import com.ditchoom.io.testkit.contract.BidiStreamContract
import com.ditchoom.io.testkit.contract.BidiStreamsContract
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.EarlyBidiStreamsContract
import com.ditchoom.io.testkit.contract.EarlyUniStreamsContract
import com.ditchoom.io.testkit.contract.PairClose
import com.ditchoom.io.testkit.contract.ResettablePair
import com.ditchoom.io.testkit.contract.ResettableSendStreamContract
import com.ditchoom.io.testkit.contract.StoppablePair
import com.ditchoom.io.testkit.contract.StoppableReceiveStreamContract
import com.ditchoom.io.testkit.contract.UniConnection
import com.ditchoom.io.testkit.contract.UniStreamsContract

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
            BidiConnection(connection.local, connection.remote, connection::completeHandshake, connection::closedByLocal)
        },
    )

class MemoryEarlyUniStreamsContractTests :
    EarlyUniStreamsContract<MemorySendStream, MemoryReceiveStream>(
        ContractFactory {
            val connection = MemoryConnection()
            UniConnection(connection.local, connection.remote, connection::completeHandshake, connection::closedByLocal)
        },
    )
