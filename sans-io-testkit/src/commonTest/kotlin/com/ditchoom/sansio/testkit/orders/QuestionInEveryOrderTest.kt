package com.ditchoom.sansio.testkit.orders

import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.after
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The example of the guide `every-order.md`, run: the machine as it stands there has a fault, and the one line that cures it. */
class QuestionInEveryOrderTest {
    @Test
    fun theOneAnsweredTwiceIsFound() {
        val broken = assertFailsWith<OrderBroken> { everyOrder { oneQuestion(::Asking) } }
        println(broken.message)
        assertEquals("every wait is answered once", broken.rule)
        assertEquals(listOf("the app asks", "time passes to 1000 ms", "the client is woken as it asked for"), broken.order)
    }

    @Test
    fun theCuredOneHoldsInEveryOrder() {
        val run = everyOrder { oneQuestion { within, tell -> Asking(within, tell, answersOnce = true) } }
        println(run)
        run.assertComplete()
    }
}

/** Asks one question, and tells the app its answer: what the server said, that it took too long, or how the connection ended. */
private class Asking(
    private val within: Duration,
    private val tell: (String) -> Unit,
    private val answersOnce: Boolean = false,
) : Machine {
    private enum class Stage { Quiet, Owed, Asked, Over }

    private var stage = Stage.Quiet
    private var limit = Nanos(0)

    /** The app asks, once. The link has to be flushed after it. */
    fun ask() {
        if (stage == Stage.Quiet) stage = Stage.Owed else tell("the connection ended")
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        if (stage == Stage.Owed && out.buffer().remaining() > 0) {
            out.buffer().writeByte('?'.code.toByte())
            out.cut(Mark.EndOfMessage)
            limit = now.after(within)
            stage = Stage.Asked
        }
        if (stage != Stage.Asked) return Next.Idle
        if (now.raw < limit.raw) return Next.wakeAt(limit)
        answer("too late")
        return Next.Idle
    }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        while (input.bytes.remaining() > 0) {
            val byte = input.bytes.readByte()
            if (byte == '!'.code.toByte()) answer("yes")
        }
        return Want.More
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        if (stage == Stage.Owed || stage == Stage.Asked) answer("the connection ended")
        stage = Stage.Over
    }

    private fun answer(said: String) {
        if (answersOnce && stage == Stage.Over) return
        stage = Stage.Over
        tell(said)
    }
}

/** Answers every question. */
private class Answering : Machine {
    private var owed = 0

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        while (owed > 0 && out.buffer().remaining() > 0) {
            out.buffer().writeByte('!'.code.toByte())
            out.cut(Mark.EndOfMessage)
            owed--
        }
        return Next.Idle
    }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        while (input.bytes.remaining() > 0) if (input.bytes.readByte() == '?'.code.toByte()) owed++
        return Want.More
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = Unit
}

private fun World.oneQuestion(made: (Duration, (String) -> Unit) -> Asking) {
    lateinit var wait: Awaited
    val asking = made(1.seconds) { wait.answered(it) }
    val client = link("the client", asking)
    val server = link("the server", Answering())
    joined(client, server)

    var asked = false
    wait = awaits("the question", at = client) { asked }
    may("the app asks", client) {
        asked = true
        asking.ask()
        client.harness.flush()
    }
    may("the client's network goes away", client) { client.harness.lose() }
}
