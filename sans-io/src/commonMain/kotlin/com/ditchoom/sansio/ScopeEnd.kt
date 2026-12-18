package com.ditchoom.sansio

/**
 * Why a connection owner ended. Every close the owner asks for tells it ([CloseAsker.Owner]), so an observer sees whether a
 * connection ended with its scope's block, a shutdown, a drain or a parent, and never has to guess.
 */
@ExperimentalSansIoApi
public sealed interface ScopeEnd {
    /** What facts print. */
    public val name: String

    /** The scope's block returned. */
    public object BlockReturned : ScopeEnd {
        override val name: String get() = "BlockReturned"

        override fun toString(): String = name
    }

    /** The scope's block threw. */
    public object BlockThrew : ScopeEnd {
        override val name: String get() = "BlockThrew"

        override fun toString(): String = name
    }

    /** The scope's block was cancelled, or the coroutine scope a stored owner was made from ended. */
    public object Cancelled : ScopeEnd {
        override val name: String get() = "Cancelled"

        override fun toString(): String = name
    }

    /** The app called shutdown. */
    public object ShutdownCalled : ScopeEnd {
        override val name: String get() = "ShutdownCalled"

        override fun toString(): String = name
    }

    /** The app called drain. */
    public object Drained : ScopeEnd {
        override val name: String get() = "Drained"

        override fun toString(): String = name
    }

    /** The owner this one is a group or a nested scope of ended, for the reason [parent] says. */
    public class ParentEnded(
        public val parent: ScopeEnd,
    ) : ScopeEnd {
        override val name: String get() = "ParentEnded(${parent.name})"

        override fun toString(): String = name
    }
}
