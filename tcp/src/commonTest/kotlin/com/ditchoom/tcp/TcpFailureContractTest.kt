package com.ditchoom.tcp

import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.testkit.contract.FailureTreeContract

/** TCP's own failure tree passes the published failure-tree contract. */
class TcpFailureContractTest : FailureTreeContract() {
    override val leaves: List<Failure> = listOf(TcpFailure.ListenerNotBound)

    override fun exceptionOf(leaf: Failure): Throwable = TcpException(leaf as TcpFailure)

    override fun messageOf(leaf: Failure): String = (leaf as TcpFailure).description
}
