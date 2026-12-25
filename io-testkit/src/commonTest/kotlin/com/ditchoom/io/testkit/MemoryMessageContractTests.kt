@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.bytes
import com.ditchoom.io.message.MessageLimit
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.LimitedMessagePair
import com.ditchoom.io.testkit.contract.LossyChannelContract
import com.ditchoom.io.testkit.contract.LossyPair
import com.ditchoom.io.testkit.contract.MessageChannelContract
import com.ditchoom.io.testkit.contract.MessageLimitContract
import com.ditchoom.io.testkit.contract.MessagePair
import com.ditchoom.io.testkit.contract.MessageStreamContract
import com.ditchoom.io.testkit.message.MemoryKind
import com.ditchoom.io.testkit.message.memoryLossyPair
import com.ditchoom.io.testkit.message.memoryMessagePair
import com.ditchoom.io.testkit.wait.handClock
import com.ditchoom.sansio.Clock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope

/** The time of the test a contract's fixture is made in. */
private suspend fun testsClock(): Clock =
    TestScope(currentCoroutineContext()[TestCoroutineScheduler] ?: error("made outside a test")).handClock()

private const val SMALL_LIMIT = 16L

private suspend fun limited(): LimitedMessagePair<MemoryKind, MemoryStreamCode> {
    val bytesLimit = (MessageLimit.of(SMALL_LIMIT.bytes) as MessageLimit.Made.Limit).limit
    val (left, right) = memoryMessagePair(rightReceives = bytesLimit, clock = testsClock())
    return LimitedMessagePair(left, right, MemoryKind.Binary, SMALL_LIMIT, ::MemoryStreamCode) { left.sendPastTheLimit(it) }
}

/** The in-memory message channel is held to the same rules as every engine's: it is what the others are compared with. */
class MemoryMessageChannelContractTests :
    MessageChannelContract<MemoryKind, MemoryStreamCode>(
        ContractFactory {
            val (left, right) = memoryMessagePair(clock = testsClock())
            MessagePair(left, right, MemoryKind.Text, ::MemoryStreamCode)
        },
    )

class MemoryMessageLimitContractTests : MessageLimitContract<MemoryKind, MemoryStreamCode>(ContractFactory { limited() })

class MemoryMessageStreamContractTests : MessageStreamContract<MemoryKind, MemoryStreamCode>(ContractFactory { limited() })

class MemoryLossyChannelContractTests :
    LossyChannelContract(
        ContractFactory {
            val (left, right) = memoryLossyPair(capacity = 4)
            LossyPair(left, right, 4, left::sever)
        },
    )
