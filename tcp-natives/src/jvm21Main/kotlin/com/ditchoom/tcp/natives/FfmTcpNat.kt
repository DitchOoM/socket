@file:Suppress("unused") // Loaded at runtime via multi-release JAR

package com.ditchoom.tcp.natives

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle

/**
 * `libditchoom_tcpnat` over FFM downcalls to its `tn_*` functions, JDK 21 and newer. The handles are `static final`, so C2
 * compiles each as a direct native call. The descriptor of a channel is JNI's ([JniTcpNat.fdOf0], a private field no FFM call can
 * read), and the library is loaded by JNI first, so one process holds it once.
 *
 * Bound to the library [TcpNatLibrary.extractedPath] extracts, for the process lifetime. Reach it through [TcpNatLibrary.open].
 */
internal object FfmTcpNat : TcpNat {
    init {
        // First of all of java.lang.foreign: see com.ditchoom.io.ForeignMemory.
        MemorySegment.NULL.address().let { }
    }

    private val linker: Linker = Linker.nativeLinker()

    init {
        // JNI first: loads and checks the library, and gives the descriptor lookup.
        TcpNatLibrary.jni()
    }

    private val lookup: SymbolLookup = openLibrary()

    private fun openLibrary(): SymbolLookup {
        val path = TcpNatLibrary.extractedPath()
        try {
            return SymbolLookup.libraryLookup(path, Arena.global()).also { checkExports(TcpNatLibrary.EXPORTS, it::find) }
        } catch (refused: IllegalArgumentException) {
            throw TcpNatLoadRefusal.LibraryUnloadable(path.toString(), refused)
        }
    }

    /** Refuses a library that lacks any of [names]: [find] answers whether the library exports one. */
    fun checkExports(
        names: List<String>,
        find: (String) -> java.util.Optional<*>,
    ) {
        val missing = names.filter { find(it).isEmpty }
        if (missing.isNotEmpty()) throw TcpNatLoadRefusal.MissingSymbol(missing)
    }

    private fun downcall(
        name: String,
        desc: FunctionDescriptor,
    ): MethodHandle = linker.downcallHandle(lookup.find(name).orElseThrow { TcpNatLoadRefusal.MissingSymbol(listOf(name)) }, desc)

    @JvmField
    val hSetUnsentLowat: MethodHandle = downcall("tn_set_unsent_lowat", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT))

    @JvmField
    val hPutOnInterface: MethodHandle = downcall("tn_put_on_interface", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT))

    @JvmField
    val hUnsentLowat: MethodHandle = downcall("tn_unsent_lowat", FunctionDescriptor.of(JAVA_LONG, JAVA_INT))

    @JvmField
    val hUnsent: MethodHandle = downcall("tn_unsent", FunctionDescriptor.of(JAVA_LONG, JAVA_INT))

    @JvmField
    val hStrerror: MethodHandle = downcall("tn_strerror", FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT))

    @JvmField
    val hRoundTrip: MethodHandle = downcall("tn_round_trip_nanos", FunctionDescriptor.of(JAVA_LONG, JAVA_INT))

    override val backend: TcpNat.Backend get() = TcpNat.Backend.Ffm

    override fun fdOf(channel: Any): Int = JniTcpNat.fdOf0(channel)

    override fun setUnsentLowat(
        fd: Int,
        bytes: Int,
    ): Int = hSetUnsentLowat.invokeExact(fd, bytes) as Int

    override fun putOnInterface(
        fd: Int,
        index: Int,
    ): Int = hPutOnInterface.invokeExact(fd, index) as Int

    override fun unsentLowat(fd: Int): Long = hUnsentLowat.invokeExact(fd) as Long

    override fun unsent(fd: Int): Long = hUnsent.invokeExact(fd) as Long

    override fun strerror(
        errno: Int,
        into: java.nio.ByteBuffer,
    ): Int = hStrerror.invokeExact(errno, MemorySegment.ofBuffer(into), into.remaining()) as Int

    override fun roundTripNanos(fd: Int): Long = hRoundTrip.invokeExact(fd) as Long
}
