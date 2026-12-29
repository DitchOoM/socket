package com.ditchoom.http.h3.webtransport

import com.ditchoom.quic.QuicStreamId
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A session is admitted while the connection says goodbye, over the real [WebTransportSessions]. In every order a session that got in was asked
 * to wind down: one that was not would hold the connection's close up to its limit, and its app would never hear why.
 *
 * [MarkedBesideModel] is the control: a table whose goodbye is a mark beside it. It must fail.
 */
abstract class WebTransportGoodbyeModel {
    protected abstract fun admit()

    protected abstract fun goodbye()

    /** The sessions that got in, and those of them that were asked. */
    protected abstract fun admitted(): Int

    protected abstract fun asked(): Int

    @Operation(runOnce = true)
    fun aSessionComes() = admit()

    @Operation(runOnce = true)
    fun theConnectionSaysGoodbye() = goodbye()

    @Validate
    fun whoGotInWasAsked() {
        goodbye()
        check(asked() == admitted()) { "${admitted()} sessions got in, ${asked()} were asked to wind down" }
    }
}

class RealWebTransportGoodbyeModel : WebTransportGoodbyeModel() {
    private val table: WebTransportSessions = testSessions(limit = WebTransportSessionLimit(1u))
    private val said = AtomicInteger()

    override fun admit() {
        val got = table.admit(QuicStreamId(0))
        if (got is SessionAdmit.Admitted) got.session.opened()
    }

    override fun goodbye() {
        if (said.getAndSet(1) == 0) table.drainAll()
    }

    override fun admitted(): Int = table.size

    override fun asked(): Int = table.live().count { it.state() === SessionState.Draining }
}

class MarkedBesideModel : WebTransportGoodbyeModel() {
    private val closing = AtomicInteger()
    private val session = AtomicInteger()
    private val said = AtomicInteger()

    override fun admit() {
        if (closing.get() == 0) session.set(IN)
    }

    override fun goodbye() {
        if (said.getAndSet(1) != 0) return
        closing.set(1)
        session.compareAndSet(IN, ASKED)
    }

    override fun admitted(): Int = if (session.get() == 0) 0 else 1

    override fun asked(): Int = if (session.get() == ASKED) 1 else 0

    private companion object {
        const val IN = 1
        const val ASKED = 2
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { actor(WebTransportGoodbyeModel::aSessionComes) }
                thread { actor(WebTransportGoodbyeModel::theConnectionSaysGoodbye) }
            }
        }

class WebTransportGoodbyeLincheckTest {
    @Test
    fun aSessionThatGotInWasAskedToWindDown() = options().check(RealWebTransportGoodbyeModel::class.java)
}

class MarkedBesideLincheckTest {
    @Test
    fun aGoodbyeMarkedBesideTheTableIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(MarkedBesideModel::class.java) }
        assertContains(found.stackTraceToString(), "1 sessions got in, 0 were asked")
    }
}
