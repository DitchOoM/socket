package com.ditchoom.quic.quiche

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionMemory
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.transport.tls.ApplicationProtocol
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.time.TestTimeSource

private val SERVER = QuicSessionKey.of(Host("example.test"), Port(443), QuicClientOptions.Default)

/**
 * Two connections to one server take its token, one hands it back unused, and the server gives a new one, over the real [AddressTokenMemory].
 * In every order a token is out with one connection at a time (a server takes a token used twice for an attack), and the new one is not
 * replaced by the old.
 *
 * [PutsBackWhateverStandsModel] is the control: a memory that puts a token back without a look at what stands there. It must fail.
 */
abstract class AddressTokenMemoryModel {
    private val out = ConcurrentLinkedQueue<Int>()
    private val twice = ConcurrentLinkedQueue<Int>()

    /** The token's number, or 0 for none. */
    protected abstract fun take(): Int

    protected abstract fun putBack(token: Int)

    protected abstract fun keep(token: Int)

    private fun taken(): Int {
        val token = take()
        if (token != 0) {
            if (token in out) twice += token
            out += token
        }
        return token
    }

    @Operation(runOnce = true)
    fun oneIsKept() = keep(OLD)

    @Operation(runOnce = true)
    fun oneTakesItAndPutsItBack() {
        val token = taken()
        if (token == 0) return
        out -= token
        putBack(token)
    }

    @Operation(runOnce = true)
    fun anotherTakesIt() = taken().let { }

    @Operation(runOnce = true)
    fun theServerGivesANewOne() = keep(NEW)

    @Validate
    fun aTokenIsOutOnceAndTheNewOneStays() {
        check(twice.isEmpty()) { "two connections have the token ${twice.first()}" }
        val left = take()
        check(left == NEW || NEW in out) { "the new token is gone, and $left is there" }
    }

    protected companion object {
        const val OLD = 1
        const val NEW = 2
    }
}

class RealAddressTokenMemoryModel : AddressTokenMemoryModel() {
    private val memory = AddressTokenMemory(TestTimeSource())
    private val buffers = AtomicReference<Map<Int, ReadBuffer>>(emptyMap())

    override fun take(): Int =
        when (val got = memory.take(SERVER)) {
            is KeptToken.None -> 0
            is KeptToken.Held -> {
                val number = got.token[got.token.position()].toInt()
                buffers.updateAndGet { it + (number to got.token) }
                number
            }
        }

    override fun putBack(token: Int) = memory.restore(SERVER, buffers.get().getValue(token))

    override fun keep(token: Int) {
        val bytes = BufferFactory.managed().allocate(1.bytes)
        bytes.writeByte(token.toByte())
        bytes.resetForRead()
        memory.keep(SERVER, bytes)
    }
}

/** As above, over the memory of session tickets: a ticket used twice lets who watches the network tie the two connections together. */
class RealSessionMemoryModel : AddressTokenMemoryModel() {
    private val memory = QuicSessionMemory(TestTimeSource())
    private val tickets =
        listOf(OLD, NEW).associateWith { number ->
            val bytes = BufferFactory.managed().allocate(1.bytes)
            bytes.writeByte(number.toByte())
            bytes.resetForRead()
            QuicSessionTicket.restore(bytes, ApplicationProtocol("h3"))
        }

    override fun take(): Int =
        when (val got = memory.takeNow(SERVER)) {
            is QuicSessionTicketState.Issued -> tickets.entries.first { it.value === got.ticket }.key
            else -> 0
        }

    override fun putBack(token: Int) = memory.restoreNow(SERVER, tickets.getValue(token))

    override fun keep(token: Int) = memory.keepNow(SERVER, tickets.getValue(token))
}

class PutsBackWhateverStandsModel : AddressTokenMemoryModel() {
    private val held = AtomicReference(0)

    override fun take(): Int = held.getAndSet(0)

    override fun putBack(token: Int) = held.set(token)

    override fun keep(token: Int) = held.set(token)
}

private fun options() =
    shortModel().addCustomScenario {
        initial { actor(AddressTokenMemoryModel::oneIsKept) }
        parallel {
            thread { actor(AddressTokenMemoryModel::oneTakesItAndPutsItBack) }
            thread { actor(AddressTokenMemoryModel::anotherTakesIt) }
            thread { actor(AddressTokenMemoryModel::theServerGivesANewOne) }
        }
    }

class AddressTokenMemoryLincheckTest {
    @Test
    fun aTokenIsOutWithOneConnectionAndANewerOneStays() = options().check(RealAddressTokenMemoryModel::class.java)

    @Test
    fun aTicketIsOutWithOneConnectionAndANewerOneStays() = options().check(RealSessionMemoryModel::class.java)
}

class PutsBackWhateverStandsLincheckTest {
    @Test
    fun anOldTokenPutBackOverANewOneIsCaught() =
        caughtSaying("the new token is gone") { options().check(PutsBackWhateverStandsModel::class.java) }
}
