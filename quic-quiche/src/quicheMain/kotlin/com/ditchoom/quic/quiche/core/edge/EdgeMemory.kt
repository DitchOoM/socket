package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.sansio.PassCounter
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.pool.MemoryHold
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.core.conn.FlightArena
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.nativeBytes

/**
 * Every piece of native memory one client connection, or one server, holds from the caller's factory, freed together
 * once it is released. A factory whose memory cannot carry datagrams fails the connect or the serve, typed, before any
 * socket exists. Not thread-safe: it has one owner at a time, the setup until its loop takes it over (see [ClientSetup]
 * and [SetupOwner]), and only that owner calls [freeAll].
 */
internal class EdgeMemory(
    private val factory: BufferFactory,
) {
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

    fun native(size: Int): NativeBytes {
        val buffer = factory.allocate(size.bytes)
        return when (val addressed = NativeBytes.of(buffer)) {
            is Addressed.Native -> addressed.bytes.also { owned.add(it) }
            is Addressed.NotAddressable -> raise(Raised.FactoryNotNative(buffer), QuicCloseCircumstance.HandshakeFailed)
        }
    }

    /** [size] bytes more, on the owner's thread once it runs: memory without an address is freed and answered as such. */
    fun more(size: Int): Addressed {
        val buffer = factory.allocate(size.bytes)
        val addressed = NativeBytes.of(buffer)
        when (addressed) {
            is Addressed.Native -> owned.add(addressed.bytes)
            is Addressed.NotAddressable -> buffer.freeNativeMemory()
        }
        return addressed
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
            passes,
        ) { factory.nativeBytes(datagrams.bytes) }.also { shared -> alsoReleases(shared::close) }

    fun freeAll() {
        for (bytes in owned) bytes.free()
        owned.clear()
        for (claim in claims) claim.release()
        claims.clear()
        for (release in releases) release()
        releases.clear()
    }
}
