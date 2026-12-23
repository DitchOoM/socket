@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi

/** Where common code gets its datagram engine. */
@InternalDatagramLoopApi
object DatagramEngines {
    /**
     * The engine of the platform this runs on: qnet's batched calls on Linux, macOS and Android, the JDK's channel where a JVM has no qnet
     * (Windows), Network.framework for a connected socket on Apple. [factory] gives the memory the engine's own records live in; native
     * engines refuse to open a link over one that gives managed memory.
     *
     * It waits for nothing, on any thread, and neither do [EngineFound.Ready.loops] and [DatagramLoops.host]: a library is loaded by the first
     * [DatagramEngine.open], which may wait, and by a loop's own thread.
     */
    fun ofThisHost(factory: BufferFactory): EngineFound = engineOfThisHost(factory)
}

/** Whether this platform has a datagram engine. Closed. */
@InternalDatagramLoopApi
sealed interface EngineFound {
    /** This platform has [engine]. */
    sealed interface Ready : EngineFound {
        val engine: DatagramEngine

        /** Threads for any number of machines over links of [engine], on [clock]; close them when nothing runs there any more. */
        fun loops(
            clock: Clock,
            options: LoopsOptions = LoopsOptions.Default,
        ): DatagramLoops
    }

    @Value
    class Unavailable(
        val why: NoEngine,
    ) : EngineFound
}

/** Why a platform has no datagram engine. A value and not a closed set: compare it with the ones named here, and expect others. */
@InternalDatagramLoopApi
class NoEngine private constructor(
    private val name: String,
) {
    override fun toString(): String = "NoEngine.$name"

    @InternalDatagramLoopApi
    companion object {
        /** A browser gives a page no UDP socket. */
        val Browser: NoEngine = NoEngine("Browser")

        /** Node has UDP sockets ([UdpSocket] uses them), and this library no link over them. */
        val Node: NoEngine = NoEngine("Node")

        /** A WebAssembly module has the sockets its host gives it, and this library uses none. */
        val WasmHost: NoEngine = NoEngine("WasmHost")
    }
}

/** An engine, and [makeLoops] over its links. */
internal class EngineOfAHost(
    override val engine: DatagramEngine,
    private val makeLoops: (Clock, LoopsOptions) -> DatagramLoops,
) : EngineFound.Ready {
    override fun loops(
        clock: Clock,
        options: LoopsOptions,
    ): DatagramLoops = makeLoops(clock, options)
}

internal expect fun engineOfThisHost(factory: BufferFactory): EngineFound
