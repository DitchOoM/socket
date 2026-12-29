@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import platform.posix.SHUT_RDWR
import platform.posix.SOL_SOCKET
import platform.posix.SO_LINGER
import platform.posix.close
import platform.posix.linger
import platform.posix.setsockopt
import platform.posix.shutdown
import kotlin.concurrent.atomics.AtomicInt

/** What the last thing a socket's peer hears is, when its descriptor is shut. */
@InternalIoApi
enum class LastWord {
    /** Both directions are shut down, which ends a wait on the socket: the peer hears the end. */
    End,

    /** The close lingers zero: what is unsent is dropped and the peer hears a reset. Nothing is shut down, as that would send an end first. */
    Reset,
}

/**
 * A socket's descriptor, owned so that nothing can name its number once the number is free: a descriptor closed while a thread is about to
 * read it, or while a loop still watches it, would give both somebody else's socket.
 *
 * Every call on it runs inside [use], which admits it in one compare-and-set. [shut] admits no more. It is closed by whoever is last out,
 * once it was shut, every [use] has returned and [leave] was told that no loop watches it: the proof is made by the loop alone, so a close
 * ahead of that does not compile.
 */
@InternalIoApi
class SeatedDescriptor(
    @PublishedApi internal val fd: Int,
) {
    /** [SHUT], [OFF], [CLOSING], and above them the calls inside, [ONE_CALL] each. */
    private val state = AtomicInt(0)

    init {
        Census.held.addAndFetch(1).let { }
    }

    /** Any thread. */
    fun isOpen(): Boolean = state.load() and SHUT == 0

    /** What a poller watches. Loop thread, while it is seated or about to be: it stays open until [leave]. */
    val ref: SocketRef = SocketRef { if (isOpen()) PollHandle.Descriptor(fd) else PollHandle.NotPolled }

    /** Any thread: [call] with the descriptor, which stays open until it returns, or [gone] once it was shut. [call] cannot suspend. */
    inline fun <T> use(
        gone: T,
        crossinline call: (fd: Int) -> T,
    ): T {
        if (!enter()) return gone
        try {
            return call(fd)
        } finally {
            exit()
        }
    }

    /** Any thread: its owner closes it, which ends when the descriptor is closed; a goodbye may go on until then (see [awaitDescriptorClosesEnded][com.ditchoom.io.loop.edge.awaitDescriptorClosesEnded]). */
    fun closeBegins() {
        while (true) {
            val now = state.load()
            if (now and CLOSING != 0) return
            if (state.compareAndSet(now, now or CLOSING)) return Census.closes.begun()
        }
    }

    /** Any thread, the first one says [last]: no call is admitted from now on. */
    fun shut(last: LastWord) {
        closeBegins()
        while (true) {
            val now = state.load()
            if (now and SHUT != 0) return
            if (state.compareAndSet(now, (now or SHUT) + ONE_CALL)) break
        }
        try {
            when (last) {
                LastWord.End -> shutdown(fd, SHUT_RDWR)
                LastWord.Reset -> lingerZero()
            }
        } finally {
            exit()
        }
    }

    /** The loop let go of the descriptor, as [proof] says, or never had it. */
    fun leave(
        @Suppress("UNUSED_PARAMETER") proof: OffThePoller,
    ) {
        while (true) {
            val now = state.load()
            if (now and OFF != 0) return
            if (state.compareAndSet(now, now or OFF)) return closeIfLast(now or OFF)
        }
    }

    @PublishedApi
    internal fun enter(): Boolean {
        while (true) {
            val now = state.load()
            if (now and SHUT != 0) return false
            if (state.compareAndSet(now, now + ONE_CALL)) return true
        }
    }

    @PublishedApi
    internal fun exit() {
        while (true) {
            val now = state.load()
            if (state.compareAndSet(now, now - ONE_CALL)) return closeIfLast(now - ONE_CALL)
        }
    }

    /** Each step of the state is made once, and none follows this one: one thread closes. */
    private fun closeIfLast(reached: Int) {
        if (reached != SHUT or OFF or CLOSING) return
        close(fd)
        Census.held.addAndFetch(-1).let { }
        Census.closes.ended()
    }

    private fun lingerZero() {
        memScoped {
            val zero = alloc<linger>()
            zero.l_onoff = 1
            zero.l_linger = 0
            setsockopt(fd, SOL_SOCKET, SO_LINGER, zero.ptr, sizeOf<linger>().convert())
        }
    }

    companion object {
        private const val SHUT = 1
        private const val OFF = 2
        private const val CLOSING = 4
        private const val ONE_CALL = 8

        /** Descriptors of this process that a loop's sockets hold: a socket nobody closed stays counted. */
        val heldNow: Int get() = Census.held.load()
    }
}

/** Every [SeatedDescriptor] of this process, and the closes of them that go on. */
internal object Census {
    val held = AtomicInt(0)
    val closes = CloseAccounts()
}
