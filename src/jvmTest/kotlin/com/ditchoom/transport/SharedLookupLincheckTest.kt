@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Callers of one name that join its lookup and leave it while a lookup thread begins and ends it. [Validate] gives the threads whatever is
 * still queued, and then every caller that stayed has its answer, and no lookup is left under way.
 */
internal abstract class LookupModel<L : Any> {
    private val stayed = ConcurrentLinkedQueue<L>()

    protected abstract fun ask(): L

    protected abstract fun leave(lookup: L)

    /** A lookup thread takes one queued lookup; false when none is queued. */
    protected abstract fun runOne(): Boolean

    protected abstract fun isAnswered(lookup: L): Boolean

    /** How many lookups are queued for a thread. */
    protected abstract fun queued(): Int

    @Operation
    fun stays() {
        stayed += ask()
    }

    @Operation
    fun leaves() = leave(ask())

    @Operation
    fun thread() = runOne().let { }

    @Validate
    fun everyoneWhoStayedIsAnswered() {
        do {
            val hadOne = runOne()
        } while (hadOne)
        check(stayed.all(::isAnswered)) { "a caller waits for a lookup that nobody makes" }
        ask().let { }
        check(queued() == 1) { "a lookup that is over is still joined" }
    }
}

internal class BlockingHostResolverModel : LookupModel<SharedLookup>() {
    private val threads =
        object : CoroutineDispatcher() {
            val queue = ConcurrentLinkedQueue<Runnable>()

            override fun dispatch(
                context: CoroutineContext,
                block: Runnable,
            ) {
                queue += block
            }
        }
    private val found = Resolution.Resolved(listOf(IpAddress.LoopbackV4))
    private val resolver = BlockingHostResolver(threads, { AskedOn.Unseen }) { found }
    private val question = BlockingHostResolver.Question(Host("slow.test") as Host.Name, AskedOn.Unseen)

    override fun ask(): SharedLookup = resolver.joined(question)

    override fun leave(lookup: SharedLookup) = lookup.left()

    override fun runOne(): Boolean {
        val next = threads.queue.poll() ?: return false
        next.run()
        return true
    }

    override fun isAnswered(lookup: SharedLookup): Boolean = lookup.answer.isCompleted

    override fun queued(): Int = threads.queue.size
}

/** Control: a caller that leaves reads the number of callers and writes it back, with nothing between the two. */
internal class ReadThenLeaveModel : LookupModel<ReadThenLeaveModel.Counted>() {
    class Counted {
        val callers = AtomicInteger(1)

        @Volatile
        var isAnswered = false
    }

    private val current = AtomicReference<Counted?>()
    private val queue = ConcurrentLinkedQueue<Counted>()

    override fun ask(): Counted {
        while (true) {
            val now = current.get()
            if (now != null && now.callers.getAndUpdate { if (it == 0) 0 else it + 1 } != 0) return now
            val fresh = Counted()
            if (current.compareAndSet(now, fresh)) {
                queue += fresh
                return fresh
            }
        }
    }

    override fun leave(lookup: Counted) {
        val callers = lookup.callers.get()
        if (callers > 0) lookup.callers.set(callers - 1)
    }

    override fun runOne(): Boolean {
        val next = queue.poll() ?: return false
        if (next.callers.get() > 0) next.isAnswered = true
        current.compareAndSet(next, null)
        return true
    }

    override fun isAnswered(lookup: Counted): Boolean = lookup.isAnswered

    override fun queued(): Int = queue.size
}

/** The one who leaves is alone when the other comes; the thread takes the lookup between them, or after both. */
private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { actor(LookupModel<*>::leaves) }
                thread { actor(LookupModel<*>::stays) }
            }
        }.addCustomScenario {
            parallel {
                thread { actor(LookupModel<*>::leaves) }
                thread { actor(LookupModel<*>::stays) }
                thread { actor(LookupModel<*>::thread) }
            }
        }.addCustomScenario {
            parallel {
                thread {
                    actor(LookupModel<*>::stays)
                    actor(LookupModel<*>::thread)
                }
                thread {
                    actor(LookupModel<*>::leaves)
                    actor(LookupModel<*>::stays)
                }
            }
        }

class SharedLookupLincheckTest {
    @Test
    fun everyCallerThatStaysIsAnswered() = options().check(BlockingHostResolverModel::class.java)
}

class ReadThenLeaveLookupLincheckTest {
    @Test
    fun aCallerLostBetweenAReadAndAWriteIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(ReadThenLeaveModel::class.java) }
    }
}
