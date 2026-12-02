package com.ditchoom.socket.testkit.flight

/** Every coroutine a failed test left, as a platform that can list them reports it. */
internal sealed interface CoroutineDump {
    /** [text]: each coroutine's state, creation stack and suspension frame. */
    class Taken(
        val text: String,
    ) : CoroutineDump

    /** Nothing was alive but the coroutine taking the dump. */
    data object Empty : CoroutineDump

    /** [platform] cannot list coroutines, or this run does not ask it to: [reason] says which. */
    class Unavailable(
        val platform: String,
        val reason: String,
    ) : CoroutineDump
}

/** Starts listing coroutines for this process, once, when this platform can and this run asks for it. */
internal expect fun installCoroutineProbes()

/** The coroutines alive now. */
internal expect fun dumpCoroutines(): CoroutineDump
