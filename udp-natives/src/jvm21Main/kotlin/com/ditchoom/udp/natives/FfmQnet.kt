@file:Suppress("unused") // Loaded at runtime via multi-release JAR

package com.ditchoom.udp.natives

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle

/**
 * `libditchoom_qnet` over FFM downcalls to its `qn_*` functions, JDK 21 and newer. Integers and addresses cross as `int` and
 * `long`, so no call builds a `MemorySegment`. The handles are `static final`, so C2 compiles each as a direct native call
 * and not a generic handle invocation. Bound to the library [QnetLibrary.extractedPath] extracts, for the process lifetime.
 *
 * Every export is looked up when this class initialises, and the ABI version is compared: use [load], which reports a
 * library that is not the one this binding was written for as a [QnetLoadRefusal].
 */
@InternalQnetApi
object FfmQnet {
    init {
        // First of all of java.lang.foreign: see com.ditchoom.io.ForeignMemory.
        MemorySegment.NULL.address().let { }
    }

    private val linker: Linker = Linker.nativeLinker()

    // Process lifetime, never an unloadable arena: a thread that ever called into the library may outlive an unload.
    private val lookup: SymbolLookup = openLibrary()

    private fun openLibrary(): SymbolLookup {
        val path = QnetLibrary.extractedPath()
        try {
            return SymbolLookup.libraryLookup(path, Arena.global()).also { checkExports(QnetLibrary.EXPORTS, it::find) }
        } catch (refused: IllegalArgumentException) {
            throw QnetLoadRefusal.LibraryUnloadable(path.toString(), refused)
        }
    }

    private fun downcall(
        name: String,
        desc: FunctionDescriptor,
    ): MethodHandle =
        linker.downcallHandle(
            lookup.find(name).orElseThrow {
                QnetLoadRefusal.MissingSymbol(name, QnetLoadRefusal.Binding.Ffm)
            },
            desc,
        )

    /** Checks the library's ABI version; [openFfmQnet] is the way in, as it also reports a failed initialiser. */
    internal fun load(): FfmQnet {
        QnetLibrary.checkAbi(hAbiVersion.invokeExact() as Int)
        return this
    }

    /**
     * Refuses a library that lacks any of [names]: [find] answers whether the library exports one. The check [load] makes of
     * every function the binding calls, as a function of its inputs so a test can hand it a name the library does not carry.
     */
    fun checkExports(
        names: List<String>,
        find: (String) -> java.util.Optional<*>,
    ) {
        val missing = names.filter { find(it).isEmpty }
        if (missing.isNotEmpty()) throw QnetLoadRefusal.MissingSymbol(missing, QnetLoadRefusal.Binding.Ffm)
    }

    @JvmField
    val hAbiVersion: MethodHandle = downcall("qn_abi_version", FunctionDescriptor.of(JAVA_INT))

    @JvmField
    val hPollerOpen: MethodHandle = downcall("qn_poller_open", FunctionDescriptor.of(JAVA_LONG, JAVA_INT))

    @JvmField
    val hPollerAdd: MethodHandle = downcall("qn_poller_add", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT))

    @JvmField
    val hPollerModify: MethodHandle =
        downcall("qn_poller_modify", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT))

    @JvmField
    val hPollerRemove: MethodHandle = downcall("qn_poller_remove", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT))

    @JvmField
    val hPollerWait: MethodHandle = downcall("qn_poller_wait", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_LONG))

    @JvmField
    val hPollerReadyAt: MethodHandle = downcall("qn_poller_ready_at", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT))

    @JvmField
    val hPollerWake: MethodHandle = downcall("qn_poller_wake", FunctionDescriptor.of(JAVA_INT, JAVA_LONG))

    @JvmField
    val hPollerClose: MethodHandle = downcall("qn_poller_close", FunctionDescriptor.ofVoid(JAVA_LONG))

    @JvmField
    val hSpecLayout: MethodHandle = downcall("qn_spec_layout", FunctionDescriptor.of(JAVA_INT))

    @JvmField
    val hUdpOpenSocket: MethodHandle = downcall("qn_udp_open_socket", FunctionDescriptor.of(JAVA_INT, JAVA_LONG))

    @JvmField
    val hUdpCapabilities: MethodHandle = downcall("qn_udp_capabilities", FunctionDescriptor.of(JAVA_INT, JAVA_INT))

    @JvmField
    val hUdpSetGro: MethodHandle = downcall("qn_udp_set_gro", FunctionDescriptor.of(JAVA_INT, JAVA_INT))

    @JvmField
    val hUdpSetDontFragment: MethodHandle =
        downcall("qn_udp_set_dont_fragment", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT))

    @JvmField
    val hUdpSetOption: MethodHandle =
        downcall("qn_udp_set_option", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT))

    @JvmField
    val hUdpGroup: MethodHandle =
        downcall("qn_udp_group", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT))

    @JvmField
    val hInterfaceMtus: MethodHandle = downcall("qn_interface_mtus", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT))

    @JvmField
    val hUdpSend: MethodHandle =
        downcall(
            "qn_udp_send",
            FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT),
        )

    @JvmField
    val hUdpRecv: MethodHandle =
        downcall("qn_udp_recv", FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT))

    @JvmField
    val hUdpRecvCoalesced: MethodHandle =
        downcall("qn_udp_recv_coalesced", FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT))

    @JvmField
    val hUdpError: MethodHandle = downcall("qn_udp_error", FunctionDescriptor.of(JAVA_INT, JAVA_INT))

    @JvmField
    val hFdBudget: MethodHandle = downcall("qn_fd_budget", FunctionDescriptor.of(JAVA_INT))

    @JvmField
    val hHostHas: MethodHandle = downcall("qn_host_has", FunctionDescriptor.of(JAVA_INT, JAVA_LONG))

    @JvmField
    val hClose: MethodHandle = downcall("qn_close", FunctionDescriptor.of(JAVA_INT, JAVA_INT))

    @JvmField
    val hStrerror: MethodHandle = downcall("qn_strerror", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_INT))
}

/**
 * The FFM binding, with the library opened and checked.
 *
 * @throws QnetLoadRefusal when the library is absent, does not load, lacks an export, or is another ABI version.
 */
@InternalQnetApi
fun openFfmQnet(): FfmQnet {
    // The host and the artifact are answered before FfmQnet initialises: a class whose initialiser failed is never initialised again,
    // so a second open would meet a NoClassDefFoundError that carries no refusal, and a host without the library (Windows) could not
    // be told apart from a broken one. Here the refusal is raised afresh, typed, every time it is asked.
    QnetLibrary.extractedPath()
    return try {
        FfmQnet.load()
    } catch (failed: ExceptionInInitializerError) {
        // FfmQnet's initialiser failed: surface the refusal it carries, not the wrapper. Whatever else stopped it (native access denied) lasts
        // too: the class never initialises again.
        throw when (val cause = failed.cause) {
            is QnetLoadRefusal -> cause
            else -> QnetLoadRefusal.LoadStopped(cause ?: failed)
        }
    }
}
