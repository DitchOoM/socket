package com.ditchoom.http.client.whole

/** How a call takes its response's content. */
sealed interface Taking {
    /** Whole, once it has all arrived. */
    object Whole : Taking {
        override fun toString() = "whole"
    }

    /** Piece by piece, on the caller. */
    object OnCaller : Taking {
        override fun toString() = "streamed on the caller"
    }

    /** Piece by piece, on the connection's thread. */
    object OnLane : Taking {
        override fun toString() = "streamed on the connection thread"
    }

    companion object {
        val all: List<Taking> get() = listOf(Whole, OnCaller, OnLane)
    }
}

/** What a call has answered. */
sealed interface Told {
    object Waiting : Told {
        override fun toString() = "waiting"
    }

    /** Success. */
    object Ok : Told {
        override fun toString() = "Ok"
    }

    /** A failure, or the caller's own cancellation. */
    class Failed(
        private val why: String,
    ) : Told {
        override fun toString() = "failed: $why"
    }
}

/** A call under test. */
interface TestCall {
    val told: Told

    /** The content it was handed so far (ASCII). */
    val got: String

    /** The caller leaves: its coroutine cancelled. */
    fun cancel()
}

/** One call's request as its server has it. */
interface TestRequest {
    /** The connection it came on: the same object for each of that connection's requests. */
    val connection: Any

    /** Whether the server can still send on that connection. */
    val isOpen: Boolean

    /** A 2xx response to it that carries [content] (ASCII), as [framing] puts it on the wire. */
    fun response(
        framing: Framing,
        content: String,
    ): Response

    fun send(bytes: ByteArray)

    fun cut(cut: Cut)
}

/** A response as bytes. It is whole at the last one, never before. */
class Response(
    val bytes: ByteArray,
    /** Where a frame of the protocol may begin: what a cut that is itself a frame needs. */
    val boundaries: Set<Int>,
)

/** One way the protocol marks a response's length, named for a failure message. */
interface Framing

/** One way a response is cut short. */
interface Cut {
    /** A frame of the protocol: possible only at one of the response's [Response.boundaries]. */
    val isFrame: Boolean

    /** Whether the connection may carry no other call after it, the response [whole] by then or not. */
    fun endsConnection(whole: Boolean): Boolean
}

/** The caller leaves: its coroutine is cancelled. Each protocol says what that does to its connection. */
class LocalCancel(
    private val endsConnection: Boolean,
) : Cut {
    override val isFrame get() = false

    override fun endsConnection(whole: Boolean) = endsConnection && !whole

    override fun toString() = "the caller leaving"
}

/** The server, or the link, ends the connection. */
class ConnectionCut(
    private val name: String,
) : Cut {
    override val isFrame get() = false

    override fun endsConnection(whole: Boolean) = true

    override fun toString() = name
}

/**
 * One HTTP version's client against a scripted server, everything on the test's thread: a call goes as far as it can
 * inside the call that moves it ([call], [TestRequest.send], [TestRequest.cut], [TestCall.cancel]).
 */
interface WholeResponseRig {
    /** A safe call numbered [number] (its own path), taking its content as [taking]; [then] runs on the caller as it answers. */
    fun call(
        number: Int,
        taking: Taking,
        then: () -> Unit,
    ): TestCall

    /** Every request call [number] has sent, the newest last: a dial the server accepts is accepted here. */
    fun requests(number: Int): List<TestRequest>

    /** Runs [block] once, when the client next reaches [point]. */
    fun at(
        point: Any,
        block: () -> Unit,
    )

    /** Nothing received is still held, once no call is under way. */
    fun assertNothingHeld()
}
