package com.ditchoom.tcp

import com.ditchoom.outcome.Value
import com.ditchoom.transport.InternalSocketApi

/** A part an engine has, or says it has not: what a cast that finds nothing used to mean. */
sealed interface EnginePart<out T> {
    /** The engine has none. */
    data object No : EnginePart<Nothing>

    /** The engine has it: [part]. */
    @Value
    class By<out T>(
        val part: T,
    ) : EnginePart<T>
}

/**
 * What a [TcpEngine] can do beyond reading and writing, said once when the engine is made. Each side is [EnginePart.No] or [EnginePart.By] the
 * engine's own part, so a [TcpConnection] never guesses with a cast, and an engine that forgot one does not compile. What an engine knows
 * of what arrived is not a part it may lack: [TcpEngine.arrivalAtClose] makes every engine answer it.
 */
@InternalSocketApi
class EngineGiven private constructor(
    /** Whether the peer goes on taking what was written, while one write waits (Linux, Android, the JVM's loops). */
    internal val progress: EnginePart<SendProgress>,
    /** What a graceful close left undelivered, for a system that can lose it (Network.framework under TLS). */
    internal val leaves: EnginePart<LeavesAtClose>,
    /** Frames decoded on the engine's own loop ([TcpConnection] `receiveFrames`). */
    internal val loop: EnginePart<LoopReceivable>,
) {
    companion object {
        /** An engine's own parts: each side is said, [EnginePart.No] or [EnginePart.By] the part. */
        internal fun of(
            progress: EnginePart<SendProgress>,
            leaves: EnginePart<LeavesAtClose>,
            loop: EnginePart<LoopReceivable>,
        ) = EngineGiven(progress, leaves, loop)

        /** An engine whose peer's taking of a pending write can be watched, and nothing more: [progress] says how many octets went out. */
        fun sendingProgress(progress: SendProgress): EngineGiven = EngineGiven(EnginePart.By(progress), EnginePart.No, EnginePart.No)

        /** An engine that reads and writes and has no part beyond them: a test's fake, a link in memory (what it knows of delivery it says in [TcpEngine.arrivalAtClose]). */
        val Bare: EngineGiven = EngineGiven(EnginePart.No, EnginePart.No, EnginePart.No)
    }
}
