package com.ditchoom.transport.loop

import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Runnable

/**
 * What a deadline is: [DeadlineNode.Armed] is the node itself (the node being its own armed state is what lets a
 * bound cost one object and not a node plus a state wrapper), or one of these two. A node leaves armed once.
 */
@InternalSocketLoopApi
sealed interface NodeState {
    object Fired : NodeState

    object Disarmed : NodeState
}

/**
 * The cell a [DeadlineNode] keeps its [NodeState] in, compare-and-set. Platform code, so that the cell is the
 * node's own field and not a second object per deadline: the JVM extends `AtomicReference`, Kotlin/Native keeps
 * a volatile field it updates in place. Nothing public; [setInitial] is called once, from the node's
 * constructor, before the node is published.
 */
@InternalSocketLoopApi
expect abstract class StateCell() {
    protected fun setInitial(state: NodeState)

    protected fun loadState(): NodeState

    protected fun swapState(
        expected: NodeState,
        new: NodeState,
    ): Boolean
}

/**
 * A deadline: one object that is its own queue entry (the inbox's link), its own armed state, its
 * disarm handle and, in a subclass, its own action. Allocating it is the whole cost of arming a bound.
 *
 * [fire] runs on the timer thread, once, if the deadline falls due armed. [release] runs once, on the thread
 * that disarmed it, so a subclass drops what it holds (a continuation, a scope) at disarm and not when the
 * deadline would have fallen due; it never runs when the deadline fired. The two are exclusive because each
 * is behind the compare-and-set that takes the node out of the armed state.
 */
@InternalSocketLoopApi
abstract class DeadlineNode(
    private val queue: DeadlineQueue,
    val dueNanos: Long,
) : StateCell(),
    DisposableHandle,
    DeadlineQueue.Inbox,
    NodeState {
    /** Order of arming, for deadlines due at the same instant. */
    internal val seq: Long = queue.nextSeq()
    internal var next: DeadlineQueue.Inbox = DeadlineQueue.Inbox.End

    init {
        // The node is its own armed state.
        setInitial(this)
    }

    protected abstract fun fire()

    protected open fun release() = Unit

    /** Disarms the deadline; true when this call did, false when it had fired or was already disarmed. */
    fun disarm(): Boolean {
        if (loadState() !== this || !swapState(this, NodeState.Disarmed)) return false
        queue.noteDisarmed()
        release()
        return true
    }

    override fun dispose() {
        disarm()
    }

    /** Fires the action if this call is the one that takes the node from armed to fired; false when it was disarmed first. */
    internal fun fireIfArmed(
        lateness: LatenessCell,
        nowNanos: Long,
    ): Boolean {
        if (loadState() !== this || !swapState(this, NodeState.Fired)) return false
        // Recorded before the action runs, so what it reads is this fire's lateness.
        lateness.fired(nowNanos, dueNanos)
        runGuarded(::fire)
        return true
    }

    internal fun isDisarmed(): Boolean = loadState() === NodeState.Disarmed
}

/** A [DeadlineNode] that runs a [Runnable]: what the code that is not on the stream-bound path arms. */
internal class RunnableNode(
    queue: DeadlineQueue,
    dueNanos: Long,
    private var action: Runnable,
) : DeadlineNode(queue, dueNanos) {
    override fun fire() {
        action.run()
    }

    // The continuation an application's long timeout holds is dropped when the timeout is disarmed, not when it would have fired.
    override fun release() {
        action = NoAction
    }
}

private object NoAction : Runnable {
    override fun run() = Unit
}

/**
 * Runs a deadline's action. One that throws must not end the timer thread, which every other connection's
 * deadlines depend on, and must not vanish either: it is handed to [reportOnThisThread].
 */
@InternalSocketLoopApi
inline fun runGuarded(action: () -> Unit) {
    try {
        action()
    } catch (failure: Throwable) {
        reportOnThisThread(failure)
    }
}

/**
 * Reports a failure on the timer thread without ending it: on the JVM to the thread's uncaught-exception
 * handler, on Kotlin/Native to the error stream. It never throws; a failure to report has nowhere left to go.
 */
@InternalSocketLoopApi
expect fun reportOnThisThread(failure: Throwable)
