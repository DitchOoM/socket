package com.ditchoom.tcp

import com.ditchoom.outcome.FailureFacts
import com.ditchoom.sansio.testkit.contract.FailureTreeContract

/** TCP's own failure tree passes the published failure-tree contract. */
class TcpFailureContractTest : FailureTreeContract() {
    override val leaves: List<FailureFacts> = listOf(TcpFailure.ListenerNotBound)

    override fun isOpenPhase(leaf: FailureFacts): Boolean = false

    override fun exceptionOf(leaf: FailureFacts): Throwable = TcpException(leaf as TcpFailure)

    override fun messageOf(leaf: FailureFacts): String = (leaf as TcpFailure).description
}
