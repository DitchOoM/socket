package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.pool.MemoryHold
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.SocketMemoryFailed
import com.ditchoom.quic.quiche.core.conn.FlightArena
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.Asked
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.askFor
import com.ditchoom.quic.quiche.core.udp.nativeBytes
import com.ditchoom.sansio.PassCounter

/**
 * Every piece of native memory one client connection, or one server, holds from the caller's factory, freed together
 * once it is released. A factory whose memory cannot carry datagrams fails the connect or the serve, typed, before any
 * socket exists. Not thread-safe: it has one owner at a time, the setup until its loop takes it over (see [ClientSetup]
 * and [SetupOwner]), and only that owner calls [freeAll].
 */
internal class EdgeMemory(
    private val factory: BufferFactory,
) {
    private val opening = factory.whileOpening()
    private val owned = ArrayList<NativeBytes>()
    private val claims = ArrayList<MemoryHold<*>.Claim>()
    private val releases = ArrayList<() -> Unit>()

    /** Releases [claim], taken by the caller, with the rest of this memory. */
    fun releasing(claim: MemoryHold<*>.Claim) {
        claims.add(claim)
    }

    /** Runs [release], which lets go of a platform request the connection holds (a pinned radio's), with the rest. */
    fun alsoReleases(release: () -> Unit) {
        releases.add(release)
    }

    /** [size] bytes the setup needs; a factory that refuses them fails it ([whileOpening]). */
    fun native(size: Int): NativeBytes {
        val buffer = opening.allocate(size.bytes)
        return when (val addressed = NativeBytes.of(buffer)) {
            is Addressed.Native -> addressed.bytes.also { owned.add(it) }
            is Addressed.NotAddressable -> raise(Raised.FactoryNotNative(buffer), QuicCloseCircumstance.HandshakeFailed)
        }
    }

    /** [size] bytes more, on the owner's thread once it runs: memory the factory refuses, or makes without an address, is answered as none. */
    fun more(size: Int): Addressed =
        when (val one = factory.nativeBytes(size)) {
            is MadeMemory.Made -> Addressed.Native(one.bytes).also { owned.add(one.bytes) }
            is MadeMemory.Failed -> Addressed.NotAddressable
        }

    fun factory(): BufferFactory = factory

    /** A server loop's shared memory: its own from here, and the copy slots it makes on use, freed with the rest. */
    fun loopMemory(
        arenaBytes: Int,
        datagrams: DatagramClass,
        passes: PassCounter = PassCounter(),
    ): LoopMemory =
        LoopMemory(
            List(LoopMemory.COPY_SLOTS) { native(datagrams.bytes) },
            List(LoopMemory.DRAIN_SLOTS) { native(LoopMemory.DRAIN_BYTES) },
            FlightArena(native(arenaBytes)),
        ) { factory.nativeBytes(datagrams.bytes) }.countedBy(passes).also { shared -> alsoReleases(shared::close) }

    fun freeAll() {
        for (bytes in owned) bytes.free()
        owned.clear()
        for (claim in claims) claim.release()
        claims.clear()
        for (release in releases) release()
        releases.clear()
    }
}

/**
 * This factory for what a connect or a serve allocates while it sets up: what it throws is raised as the open's typed refusal, so the
 * entry point answers it as a value. The memory it makes is the factory's own.
 */
internal fun BufferFactory.whileOpening(): BufferFactory = OpeningMemory(this)

private class OpeningMemory(
    private val real: BufferFactory,
) : BufferFactory by real {
    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer =
        when (val asked = real.askFor(size, byteOrder)) {
            is Asked.Given -> asked.buffer
            is Asked.Refused -> memoryRefused(asked.failure)
        }
}

/** Raises that memory a connect or a serve starts with was refused with [failure]. */
internal fun memoryRefused(failure: Throwable): Nothing =
    raise(Raised.SocketRefused(SocketMemoryFailed(failure)), QuicCloseCircumstance.HandshakeFailed)
