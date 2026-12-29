package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.quic.quiche.caughtSaying
import com.ditchoom.quic.quiche.shortModel
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.transport.tls.ApplicationProtocol
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test

/**
 * A server's two tickets arrive on the connection's thread while the check of the server comes to its verdict on another. In every order the
 * first ticket of a server that passed is published once, no ticket twice, and none of a server that was refused.
 *
 * [KeepsAfterALookModel] is the control: a gate that looks for a verdict and keeps the ticket a step later. It must fail.
 */
abstract class TicketGateModel {
    protected val published = ConcurrentLinkedQueue<Int>()
    private val refused = AtomicBoolean()
    private val passed = AtomicBoolean()

    protected abstract fun issue(number: Int)

    protected abstract fun pass()

    protected abstract fun refuse()

    @Operation(nonParallelGroup = "connection", runOnce = true)
    fun firstTicket() = issue(FIRST)

    @Operation(nonParallelGroup = "connection", runOnce = true)
    fun secondTicket() = issue(SECOND)

    @Operation(nonParallelGroup = "check", runOnce = true)
    fun theServerPassed() {
        pass()
        passed.set(true)
    }

    @Operation(nonParallelGroup = "check", runOnce = true)
    fun theServerWasRefused() {
        refuse()
        refused.set(true)
    }

    @Validate
    fun publishedAsTheVerdictSays() {
        val all = published.toList()
        if (refused.get()) check(all.isEmpty()) { "tickets of a refused server: $all" }
        if (passed.get()) check(all.count { it == FIRST } == 1) { "the first ticket was published ${all.count { it == FIRST }} times" }
        check(all.toSet().size == all.size) { "published twice: $all" }
    }

    private companion object {
        const val FIRST = 1
        const val SECOND = 2
    }
}

class RealTicketGateModel : TicketGateModel() {
    private val tickets =
        List(3) {
            val bytes = BufferFactory.managed().allocate(1.bytes)
            bytes.writeByte(it.toByte())
            bytes.resetForRead()
            QuicSessionTicket.restore(bytes, ApplicationProtocol("h3"))
        }
    private val gate = TicketGate(TicketWait.ForTheCheck) { got -> published += tickets.indexOfFirst { it === got } }

    override fun issue(number: Int) = gate.issued(tickets[number])

    override fun pass() = gate.passed()

    override fun refuse() = gate.refused()
}

class KeepsAfterALookModel : TicketGateModel() {
    private val verdict = AtomicBoolean()
    private val held = AtomicReference<Int>()

    override fun issue(number: Int) {
        if (verdict.get()) published += number else held.compareAndSet(null, number)
    }

    override fun pass() {
        verdict.set(true)
        held.getAndSet(null)?.let { published += it }
    }

    override fun refuse() = verdict.set(false)
}

private fun options(verdict: PeerVerdict): ModelCheckingOptions =
    shortModel().addCustomScenario {
        parallel {
            thread {
                actor(TicketGateModel::firstTicket)
                actor(TicketGateModel::secondTicket)
            }
            thread {
                when (verdict) {
                    PeerVerdict.Passes -> actor(TicketGateModel::theServerPassed)
                    PeerVerdict.IsRefused -> actor(TicketGateModel::theServerWasRefused)
                }
            }
        }
    }

private enum class PeerVerdict { Passes, IsRefused }

class TicketGateLincheckTest {
    @Test
    fun theFirstTicketOfAServerThatPassedIsPublishedOnce() = options(PeerVerdict.Passes).check(RealTicketGateModel::class.java)

    @Test
    fun noTicketOfARefusedServerIsPublished() = options(PeerVerdict.IsRefused).check(RealTicketGateModel::class.java)
}

class KeepsAfterALookLincheckTest {
    @Test
    fun aTicketKeptAfterTheVerdictIsCaught() =
        caughtSaying("the first ticket was published 0 times") { options(PeerVerdict.Passes).check(KeepsAfterALookModel::class.java) }
}
