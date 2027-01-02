@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration

/** A connection that does nothing: the table only holds it. */
private class Stub(
    override val at: Where.Link = Where.Link("stub"),
) : Owned {
    override val onThrow: OnThrow = OnThrow.Cut

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): ShutdownReport = ShutdownReport.Clean.Confirmed

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): ShutdownReport = ShutdownReport.Clean.Confirmed
}

/**
 * The owner's registry against its own end: connections arrive and leave while the end scans. [Validate]: no slot is held
 * by two connections at once, the end never takes one twice, a connection that was taken or left is never both, a
 * connection the table accepted and did not give back is always in what the end took (so the end ends it), one it refused is
 * never in it (whoever opened it gave it up, and the end would wait for a connection nobody runs), and nothing is accepted
 * once the end has finished its scan.
 *
 * [CheckThenAddModel] is the control: it reads the seal before it writes its slot, so a connection can pass the check, the
 * end can seal and scan, and the connection lands in a slot nobody ends. It MUST fail.
 */
abstract class RegistryModel {
    protected val problems = ConcurrentHashMap.newKeySet<String>()

    /** Accepted and neither left nor taken so far, by identity. */
    protected val unsettled = ConcurrentLinkedQueue<Any>()
    protected val taken = ConcurrentHashMap.newKeySet<Any>()
    protected val scanned = AtomicBoolean()

    /** Answered as not held: whoever opened it gives it up. */
    private val refused = ConcurrentLinkedQueue<Owned>()

    /** Could not leave because the end's scan took it: must be in [taken] once the scan has returned. */
    private val pendingTaken = ConcurrentLinkedQueue<Any>()

    @Operation
    fun open() {
        val afterScan = scanned.get()
        val owned = Stub()
        val accepted = add(owned)
        if (accepted == null) {
            refused += owned
        } else {
            if (afterScan) problems += "accepted after the end's scan finished"
            unsettled += accepted
        }
    }

    @Operation
    fun leaveOne() {
        val one = unsettled.poll() ?: return
        // Left, or taken by the end's scan before it: never neither.
        if (!leave(one) && one !in taken) pendingTaken += one
        if (leave(one)) problems += "left twice"
    }

    @Operation(nonParallelGroup = "closer")
    fun end() {
        val all = takeAll()
        if (all.size != all.toSet().size) problems += "took one twice"
        taken.addAll(all)
        scanned.set(true)
    }

    protected abstract fun add(owned: Owned): Any?

    protected abstract fun ownedBy(placed: Any): Owned

    protected abstract fun leave(placed: Any): Boolean

    protected abstract fun takeAll(): List<Any>

    @Validate
    fun everyAcceptedOneIsLeftOrTaken() {
        check(problems.isEmpty()) { "$problems" }
        if (scanned.get()) check(pendingTaken.all { it in taken }) { "a connection that could not leave was not taken either" }
        val endedAnyway = refused.toSet()
        check(taken.none { ownedBy(it) in endedAnyway }) { "refused and taken: the end waits for a connection its opener gave up" }
        if (scanned.get()) {
            val missed = unsettled.filter { it !in taken }
            check(missed.isEmpty()) { "${missed.size} accepted but neither left nor taken: nobody would end them" }
        }
    }
}

class SlotTableModel : RegistryModel() {
    // Two slots a chunk: the model walks chunk growth and the free list with a few connections.
    private val table = SlotTable(chunkShift = 1)

    override fun add(owned: Owned): Any? = table.add(owned)

    override fun ownedBy(placed: Any): Owned = (placed as Placed).owned

    override fun leave(placed: Any): Boolean = table.leave(placed as Placed)

    override fun takeAll(): List<Any> = table.takeAll()
}

/** The control. */
class CheckThenAddModel : RegistryModel() {
    private val sealed = AtomicBoolean()
    private val bump = AtomicInteger()
    private val slots = AtomicReferenceArray<Any?>(16)

    private class Held(
        val owned: Owned,
    )

    override fun ownedBy(placed: Any): Owned = (placed as Held).owned

    override fun add(owned: Owned): Any? {
        if (sealed.get()) return null
        val slot = bump.getAndIncrement()
        val placed = Held(owned)
        slots.set(slot, placed)
        return placed
    }

    override fun leave(placed: Any): Boolean {
        for (i in 0 until slots.length()) if (slots.compareAndSet(i, placed, null)) return true
        return false
    }

    override fun takeAll(): List<Any> {
        sealed.set(true)
        val end = bump.get()
        val out = ArrayList<Any>()
        for (i in 0 until end) slots.get(i)?.let { if (slots.compareAndSet(i, it, null)) out += it }
        return out
    }
}

private fun registryOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(10_000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(RegistryModel::open)
                    actor(RegistryModel::open)
                }
                thread {
                    actor(RegistryModel::open)
                    actor(RegistryModel::leaveOne)
                }
                thread { actor(RegistryModel::end) }
            }
        }.addCustomScenario {
            initial {
                actor(RegistryModel::open)
                actor(RegistryModel::open)
            }
            parallel {
                thread {
                    actor(RegistryModel::leaveOne)
                    actor(RegistryModel::open)
                }
                thread { actor(RegistryModel::leaveOne) }
                thread { actor(RegistryModel::end) }
            }
        }.addCustomScenario {
            initial {
                actor(RegistryModel::open)
                actor(RegistryModel::leaveOne)
            }
            parallel {
                thread {
                    actor(RegistryModel::open)
                    actor(RegistryModel::open)
                }
                thread {
                    actor(RegistryModel::open)
                }
                thread { actor(RegistryModel::end) }
            }
        }

class SlotTableLincheckTest {
    @Test
    fun everyAcceptedConnectionIsLeftOrTakenAndNoSlotIsHeldTwice() {
        registryOptions().check(SlotTableModel::class.java)
    }

    @Test
    fun checkingTheSealBeforeWritingTheSlotLosesAConnection() {
        assertFailsWith<LincheckAssertionError> { registryOptions().check(CheckThenAddModel::class.java) }
    }
}
