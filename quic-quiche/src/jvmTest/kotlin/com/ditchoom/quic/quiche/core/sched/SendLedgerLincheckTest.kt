package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.caughtSaying
import com.ditchoom.quic.quiche.core.udp.SendRefusal
import com.ditchoom.quic.quiche.shortModel
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test

/**
 * One send of a socket is taken by the network while another is refused and the loop looks for news of a refusal, over the real [SendLedger].
 * In every order a socket the network took from once is never called refused after it, one refusal is the first, and its news is told at most once.
 *
 * [StoresTheRefusalModel] is the control: a ledger that writes a refusal over whatever stands. It must fail.
 */
abstract class SendLedgerModel {
    private val firsts = AtomicInteger()
    private val news = AtomicInteger()

    protected abstract fun take()

    /** Whether this was the first refusal. */
    protected abstract fun refuse(): Boolean

    protected abstract fun newsIsDue(): Boolean

    protected abstract fun isTaking(): Boolean

    @Operation(runOnce = true)
    fun oneIsTaken() = take()

    @Operation
    fun oneIsRefused() {
        if (refuse()) firsts.incrementAndGet()
    }

    @Operation(nonParallelGroup = "loop")
    fun theLoopLooks() {
        if (newsIsDue()) news.incrementAndGet()
    }

    @Validate
    fun aSocketThatSentIsNotRefused() {
        check(isTaking()) { "the network took a datagram, and the socket stands as refused" }
        check(firsts.get() <= 1) { "${firsts.get()} first refusals" }
        check(news.get() <= firsts.get()) { "news told ${news.get()} times of ${firsts.get()} first refusals" }
    }
}

class RealSendLedgerModel : SendLedgerModel() {
    private val ledger = SendLedger()

    override fun take() = ledger.taken()

    override fun refuse(): Boolean = ledger.refused(SendRefusal.HostUnreachable) == FirstRefusal.First

    override fun newsIsDue(): Boolean = ledger.takeNews() == RefusalNews.Due

    override fun isTaking(): Boolean = ledger.view() === SendRecord.Taking
}

class StoresTheRefusalModel : SendLedgerModel() {
    private val stands = AtomicReference("quiet")

    override fun take() = stands.set("taking")

    override fun refuse(): Boolean {
        val seen = stands.get()
        if (seen != "taking") stands.set("refused")
        return seen == "quiet"
    }

    override fun newsIsDue(): Boolean = false

    override fun isTaking(): Boolean = stands.get() == "taking"
}

private fun options() =
    shortModel().addCustomScenario {
        parallel {
            thread { actor(SendLedgerModel::oneIsTaken) }
            thread {
                actor(SendLedgerModel::oneIsRefused)
                actor(SendLedgerModel::oneIsRefused)
            }
            thread {
                actor(SendLedgerModel::theLoopLooks)
                actor(SendLedgerModel::theLoopLooks)
            }
        }
    }

class SendLedgerLincheckTest {
    @Test
    fun aSocketTheNetworkTookFromIsNeverCalledRefused() = options().check(RealSendLedgerModel::class.java)
}

class StoresTheRefusalLincheckTest {
    @Test
    fun aRefusalWrittenOverATakenDatagramIsCaught() =
        caughtSaying("stands as refused") { options().check(StoresTheRefusalModel::class.java) }
}
