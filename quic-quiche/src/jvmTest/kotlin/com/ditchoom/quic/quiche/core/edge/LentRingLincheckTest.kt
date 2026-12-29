package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.caughtSaying
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.shortModel
import com.ditchoom.quic.quiche.toSocketAddress
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.test.Test

/**
 * A ring of two datagrams between the thread that fills it and the one that empties it, over the real [LentRing]. In every order what was
 * put in comes out in that order, each with its own length, and nothing twice.
 *
 * [CountsBeforeItWritesModel] is the control: a ring that shows a datagram before its length is written. It must fail.
 */
abstract class LentRingModel {
    private val put = ConcurrentLinkedQueue<Int>()
    private val got = ConcurrentLinkedQueue<Int>()
    private val next = AtomicInteger()

    /** Whether there was room for a datagram of [length] bytes. */
    protected abstract fun offer(length: Int): Boolean

    /** The oldest one's length, or [NOTHING] when none waits. */
    protected abstract fun poll(): Int

    @Operation(nonParallelGroup = "producer")
    fun oneGoesIn() {
        val length = next.incrementAndGet()
        if (offer(length)) put += length
    }

    @Operation(nonParallelGroup = "consumer")
    fun oneComesOut() {
        val length = poll()
        if (length != NOTHING) got += length
    }

    @Validate
    fun eachComesOutOnceInOrder() {
        while (true) {
            val length = poll()
            if (length == NOTHING) break
            got += length
        }
        check(got.toList() == put.toList()) { "put in ${put.toList()}, came out ${got.toList()}" }
    }

    protected companion object {
        const val NOTHING = -1
    }
}

class RealLentRingModel : LentRingModel() {
    private val address = PeerKey.v4(443, 0x7F000001L).toSocketAddress()
    private val ring = LentRing(SLOTS, address)

    override fun offer(length: Int): Boolean {
        if (!ring.hasRoom()) return false
        ring.publish(length, address)
        return true
    }

    override fun poll(): Int {
        if (ring.isEmpty()) return NOTHING
        return ring.headLength().also { ring.pop() }
    }

    private companion object {
        // The memory is not looked at: which slot is whose is the ring's own count.
        val SLOTS = List(2) { nativeBytes(8) }
    }
}

class CountsBeforeItWritesModel : LentRingModel() {
    private val lengths = AtomicIntegerArray(2)
    private val added = AtomicInteger()
    private val taken = AtomicInteger()

    override fun offer(length: Int): Boolean {
        val at = added.get()
        if (at - taken.get() == 2) return false
        added.set(at + 1)
        lengths.set(at and 1, length)
        return true
    }

    override fun poll(): Int {
        val at = taken.get()
        if (at == added.get()) return NOTHING
        return lengths.get(at and 1).also { taken.set(at + 1) }
    }
}

private fun options() =
    shortModel().addCustomScenario {
        parallel {
            thread { repeat(3) { actor(LentRingModel::oneGoesIn) } }
            thread { repeat(2) { actor(LentRingModel::oneComesOut) } }
        }
    }

class LentRingLincheckTest {
    @Test
    fun whatIsPutInComesOutInOrder() = options().check(RealLentRingModel::class.java)
}

class CountsBeforeItWritesLincheckTest {
    @Test
    fun aDatagramShownBeforeItsLengthIsCaught() = caughtSaying("came out [") { options().check(CountsBeforeItWritesModel::class.java) }
}
