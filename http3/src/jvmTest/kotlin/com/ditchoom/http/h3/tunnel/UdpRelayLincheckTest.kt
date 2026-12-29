@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.server.RelayListener
import com.ditchoom.http.h3.server.RelaySender
import com.ditchoom.http.h3.server.RelaySent
import com.ditchoom.http.h3.server.RelaySocket
import com.ditchoom.http.h3.server.RelayVerdict
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ExperimentalDatagramApi
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The two tables of a relay, met by several threads at once: no order gives one address two contexts, leaves the client untold of a change,
 * sends more to an address than it may get, or keeps one sender twice.
 *
 * [LooksThenSpendsModel] is the control: an allowance that is looked at and taken afterwards. It must fail.
 */
class UdpRelayLincheckTest {
    @BeforeTest
    fun theLenderHasItsPlaces() = SteppedDoor(LENDER).let { it.knock(socketOf(it), CountingListener(), BEN, 1) }

    @Test
    fun oneAddressHasOneContext() = options().check(ContextsModel::class.java)

    @Test
    fun aSenderGetsNoMoreThanItMay() = options().check(SendersModel::class.java)

    @Test
    fun anAllowanceLookedAtAndTakenThenWouldGiveMore() {
        assertFailsWith<LincheckAssertionError> { options().check(LooksThenSpendsModel::class.java) }
    }

    @Test
    fun whoIsForgottenIsForgottenOnce() = options().check(ForgettingModel::class.java)

    @Test
    fun whoShowedThatHeReceivesIsNotPutOut() = options().threads(2).invocationsPerIteration(20_000).check(OnePlaceModel::class.java)

    private fun options() =
        ModelCheckingOptions()
            // Each model has three calls, each once, one to a thread: every scenario is those three.
            .iterations(3)
            .invocationsPerIteration(1_000)
            .threads(3)
            .actorsPerThread(1)
            .actorsBefore(0)
            .actorsAfter(0)
}

/**
 * One for every model, and used before Lincheck runs one: what is lent stands in a table of the whole process, which grows with each new lender,
 * and Lincheck puts back between two runs only part of what a growth changed.
 */
private val LENDER = DatagramLender()

private fun socketOf(door: SteppedDoor) =
    RelaySocket(door, UdpRelayLimits.Default, 0, { RelayVerdict.Allowed }, HeldClock(), BufferFactory.managed())

/** The proxy offers a context for a sender, hears the client's for the same one, and forgets it. */
internal class ContextsModel {
    private val contexts = RelayContexts<RelayPeer>(H3Role.Server, 0, 8)
    private val ben = RelayPeer(BEN, 0)

    init {
        contexts.heard(RelayCapsule.Assign(id = 2, meaning = ContextMeaning.EachNamesIts)) { Met.Nobody }
    }

    @Operation(runOnce = true)
    fun offers() = contexts.offer(ben).let { }

    @Operation(runOnce = true)
    fun hears() = contexts.heard(RelayCapsule.Assign(id = 4, meaning = ContextMeaning.One(BEN))) { Met.Known(ben) }.let { }

    @Operation(runOnce = true)
    fun forgets() = contexts.forget(ben).let { }

    @Validate
    fun theClientCanTellWhatIsOpen() {
        val open = contexts.openNow().map { it.id } - 2L
        check(open.size <= 1) { "$open for one address" }
        // What the client makes of all it was told: a context is what was acknowledged or offered, and not closed after.
        val told = LinkedHashSet<Long>()
        for (said in contexts.unsaidNow()) {
            when (said) {
                is RelayCapsule.Assign, is RelayCapsule.Ack -> told += said.id
                is RelayCapsule.Close -> told -= said.id
            }
        }
        check((told - 2L).toList() == open) { "$open are open, and the client was told of $told" }
    }
}

/** Remembers what it was told, and passes nothing on. */
internal class CountingListener : RelayListener {
    val letIn = AtomicInteger()
    val gone = AtomicInteger()

    override fun mayCall(from: SocketAddress): Boolean = true

    override fun received(
        sender: RelaySender,
        payload: ReadBuffer,
    ) = Unit

    override fun sender(
        address: SocketAddress,
        step: UdpRelaySenderStep,
    ) {
        if (step == UdpRelaySenderStep.LetIn) letIn.incrementAndGet()
    }

    override fun forgotten(sender: RelaySender) {
        gone.incrementAndGet()
    }
}

/** One sender wrote 72 octets, so 300 may go to it with their headers; three of 100 and one more are asked for at once. */
internal open class SendersModel {
    protected val door = SteppedDoor(LENDER)
    private val clock = HeldClock()
    private val socket =
        RelaySocket(door, UdpRelayLimits.Default, 0, { RelayVerdict.Allowed }, clock, BufferFactory.managed())
    private val sent = AtomicInteger()
    protected val ben: RelaySender

    init {
        door.knock(socket, CountingListener(), BEN, 72)
        ben = socket.known().single()
    }

    // Made before the threads run: to Lincheck, a loop that fills a buffer looks like one that never ends.
    private val payloads = List(3) { words(122) }

    protected open fun goes(payload: ReadBuffer): Boolean = socket.send(ben, payload) == RelaySent.Sent

    private fun sends(call: Int) {
        if (goes(payloads[call])) sent.incrementAndGet()
    }

    @Operation(runOnce = true)
    fun first() = sends(0)

    @Operation(runOnce = true)
    fun second() = sends(1)

    @Operation(runOnce = true)
    fun third() = sends(2)

    @Validate
    fun twoWent() = check(sent.get() == 2) { "${sent.get()} of 150 octets went where 300 may" }
}

/** The control: it looks what is left, and takes it afterwards. */
internal class LooksThenSpendsModel : SendersModel() {
    private val left = AtomicInteger(300)

    override fun goes(payload: ReadBuffer): Boolean {
        if (left.get() < 150) return false
        left.addAndGet(-150)
        return true
    }
}

/** A sender was silent for too long: it is swept, writes again and is written to, all at once. */
internal class ForgettingModel {
    private val door = SteppedDoor(LENDER)
    private val clock = HeldClock()
    private val socket =
        RelaySocket(door, UdpRelayLimits.Default, 0, { RelayVerdict.Allowed }, clock, BufferFactory.managed())
    private val listener = CountingListener()
    private val old: RelaySender

    /** Made before the threads run, as in [SendersModel]. */
    private val said = words(72)

    init {
        door.knock(socket, listener, BEN, 72)
        old = socket.known().single()
        clock.time += UdpRelayLimits.Default.senderSilence.inWholeNanoseconds
    }

    @Operation(runOnce = true)
    fun sweeps() = socket.forgetSilent(clock.time, listener)

    @Operation(runOnce = true)
    fun knocks() = door.knock(socket, listener, BEN, said)

    @Operation(runOnce = true)
    fun isWrittenTo() = check(socket.send(old, words(1)) == RelaySent.Forgotten) { "sent to one that was silent" }

    @Validate
    fun everyoneIsRememberedOrGone() {
        check(socket.size <= 1) { "${socket.size} of one address" }
        check(listener.letIn.get() == listener.gone.get() + socket.size) {
            "${listener.letIn} let in, ${listener.gone} told gone, ${socket.size} remembered"
        }
        check(socket.send(old, words(1)) == RelaySent.Forgotten)
    }
}

/** One place, which Ben has. He shows that he receives and Dora writes, as the relay hears them, while Carl, who waits, is judged. */
internal class OnePlaceModel {
    private val door = SteppedDoor(LENDER)
    private val socket =
        RelaySocket(door, UdpRelayLimits.Default.withSenders(1), 0, { RelayVerdict.Allowed }, HeldClock(), BufferFactory.managed())
    private val listener = CountingListener()
    private val proof = wired(shortPacket(to = 3))
    private val word = words(1)
    private val ben: RelaySender

    init {
        door.knock(socket, listener, BEN, wired(longPacket(to = 1, from = 2)))
        ben = socket.known().single()
        socket.send(ben, wired(longPacket(to = 2, from = 3))).let { }
        door.arrives(socket, listener, CARL, words(1))
    }

    @Operation(runOnce = true)
    fun hears() {
        door.arrives(socket, listener, BEN, proof)
        door.arrives(socket, listener, DORA, word)
    }

    @Operation(runOnce = true)
    fun judges() = door.judges(socket, listener)

    @Validate
    fun oneHasThePlace() {
        val one = socket.known().single()
        check(one === ben || !ben.hasAnswered()) { "Ben showed that he receives, and lost his place" }
        check(listener.letIn.get() == listener.gone.get() + 1) { "${listener.letIn} let in, ${listener.gone} told gone" }
        check(socket.send(one, words(1)) == RelaySent.Sent) { "whoever has the place is written to" }
        check(one === ben || socket.send(ben, words(1)) == RelaySent.Forgotten) { "Ben lost his place, and is written to" }
    }
}
