package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.pool.MemoryHold
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.udp.EncodedSockAddr
import kotlinx.coroutines.Runnable

/**
 * Who releases what a server's setup opened, at each step of it. A setup that fails releases through its owner at that
 * step, so the memory, the poller, the quiche config and the socket each have exactly one releaser, whatever step
 * failed. Until the loop is built the setup frees the memory, itself and then through the memory hold; from then on
 * only the loop's stop does.
 */
internal sealed interface SetupOwner {
    /** The setup frees the memory. */
    class Allocating(
        val memory: EdgeMemory,
    ) : SetupOwner

    /** The setup also closes the poller. */
    class Polled(
        val memory: EdgeMemory,
        val poller: Poller,
    ) : SetupOwner

    /** The setup also frees the quiche config. */
    class Configured(
        val memory: EdgeMemory,
        val poller: Poller,
        val config: QuicheConfig,
    ) : SetupOwner

    /**
     * The setup also closes the socket it opened, from the moment it is open: the receive slab and the io are made after, and either
     * can fail.
     */
    class Bound(
        val memory: EdgeMemory,
        val poller: Poller,
        val config: QuicheConfig,
        val socket: StackSocket,
    ) : SetupOwner

    /** The setup also closes the socket's io. */
    class Opened(
        val memory: EdgeMemory,
        val poller: Poller,
        val config: QuicheConfig,
        val socket: DatagramBatchIo,
    ) : SetupOwner

    /** The setup also frees the server's own address, encoded for quiche. */
    class Addressed(
        val memory: EdgeMemory,
        val poller: Poller,
        val config: QuicheConfig,
        val socket: DatagramBatchIo,
        val local: EncodedSockAddr,
    ) : SetupOwner

    /**
     * The memory hold owns the memory, the config, the address and the token keys: the setup releases the hold's founding
     * claim, and still closes the socket and the poller.
     */
    class Held(
        val poller: Poller,
        val socket: DatagramBatchIo,
        val hold: MemoryHold<LoopEnd>,
    ) : SetupOwner

    /** The loop owns the poller, and its memory hold the memory and the config; the setup still closes the socket. */
    class Built(
        val loop: Loop,
        val socket: DatagramBatchIo,
    ) : SetupOwner

    /** The loop owns the socket too, through its endpoint: its stop, on this thread, releases everything once. */
    class Placed(
        val loop: Loop,
    ) : SetupOwner

    /** The loop runs on a thread of its own: only its stop releases, once it is asked to. */
    class Started(
        val loop: Loop,
    ) : SetupOwner

    /** The server is built: its stop releases everything. */
    data object Served : SetupOwner
}

/** Releases what a serve that failed at this step opened, each thing once; [api] frees the quiche config. */
internal fun SetupOwner.endFailed(api: QuicheApi) {
    when (this) {
        is SetupOwner.Allocating -> memory.freeAll()
        is SetupOwner.Polled -> {
            poller.close()
            memory.freeAll()
        }
        is SetupOwner.Configured -> {
            poller.close()
            api.configFree(config)
            memory.freeAll()
        }
        is SetupOwner.Bound -> {
            socket.close()
            poller.close()
            api.configFree(config)
            memory.freeAll()
        }
        is SetupOwner.Opened -> {
            socket.close()
            poller.close()
            api.configFree(config)
            memory.freeAll()
        }
        is SetupOwner.Addressed -> {
            socket.close()
            poller.close()
            api.configFree(config)
            local.free()
            memory.freeAll()
        }
        is SetupOwner.Held -> {
            socket.close()
            poller.close()
            hold.founding.release(LoopEnd.Closed)
        }
        is SetupOwner.Built -> {
            loop.stopHere(LoopEnd.Closed)
            socket.close()
        }
        is SetupOwner.Placed -> loop.stopHere(LoopEnd.Closed)
        is SetupOwner.Started -> loop.close(Runnable { })
        is SetupOwner.Served -> Unit
    }
}
