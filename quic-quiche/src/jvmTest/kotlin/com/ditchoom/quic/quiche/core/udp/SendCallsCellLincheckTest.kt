package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.SocketRefusal
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

/**
 * Lanes and the loop send on one socket at once, and any of them may find the batched call refused: the socket steps to
 * one datagram per call once, the first refusal's reason stands, and no sender ever sees it step back.
 */
class SendCallsCellLincheckTest {
    private val cell = SendCallsCell()

    @Operation
    fun refusedNoSys() = cell.refuseBatched(SocketRefusal.ENoSys)

    @Operation
    fun refusedPerm() = cell.refuseBatched(SocketRefusal.EPerm)

    @Operation
    fun load(): String = described(cell.load())

    @Test
    fun theFirstRefusalStandsAndTheSocketNeverStepsBack() {
        ModelCheckingOptions()
            .sequentialSpecification(SendCallsSpec::class.java)
            .threads(3)
            .actorsPerThread(3)
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .check(this::class)
    }
}

private fun described(calls: SendCalls): String =
    when (calls) {
        is SendCalls.AsProbed -> "AsProbed"
        is SendCalls.OneByOne -> "OneByOne(${calls.refusal})"
    }

class SendCallsSpec {
    private var calls = "AsProbed"

    fun refusedNoSys() = refuse(SocketRefusal.ENoSys)

    fun refusedPerm() = refuse(SocketRefusal.EPerm)

    fun load(): String = calls

    private fun refuse(why: SocketRefusal) {
        if (calls == "AsProbed") calls = "OneByOne($why)"
    }
}
