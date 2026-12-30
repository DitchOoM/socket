package com.ditchoom.file

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle

/**
 * The access list of a file by the C library's own calls: `getxattr` and `lsetxattr` of `system.posix_acl_access` on Linux, `acl_get_file`
 * and `acl_set_link_np` of the extended ACL on macOS. A program that forbids foreign calls, or any other system, sees no list.
 */
internal object AccessLists {
    init {
        // First of all of java.lang.foreign: see com.ditchoom.io.ForeignMemory.
        MemorySegment.NULL.address().let { }
    }

    private val os = System.getProperty("os.name").orEmpty()
    private val linux = os.startsWith("Linux")
    private val mac = os.startsWith("Mac")

    /** What both systems' calls share: the state a call captures its errno in, and where that errno is. Built when this object loads. */
    private object Calls {
        @JvmField
        val errno: Linker.Option = Linker.Option.captureCallState("errno")

        @JvmField
        val errnoAt: Long =
            Linker.Option.captureStateLayout().byteOffset(
                java.lang.foreign.MemoryLayout.PathElement
                    .groupElement("errno"),
            )

        fun link(
            name: String,
            shape: FunctionDescriptor,
        ): MethodHandle =
            Linker.nativeLinker().downcallHandle(
                Linker
                    .nativeLinker()
                    .defaultLookup()
                    .find(name)
                    .orElseThrow(),
                shape,
                errno,
            )

        init {
            // The first read of a segment through each layout builds its accessor under a cache the whole process shares: do it here.
            Arena.ofConfined().use { it.allocate(Linker.Option.captureStateLayout()).get(JAVA_INT, errnoAt) }
        }
    }

    /** The calls of Linux's C library, linked once, when [of] or [give] first runs on a system that has them. */
    private object LinuxCalls {
        @JvmField
        val getxattr: MethodHandle = Calls.link("getxattr", FunctionDescriptor.of(JAVA_LONG, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG))

        @JvmField
        val lsetxattr: MethodHandle =
            Calls.link(
                "lsetxattr",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT),
            )
    }

    /** The calls of macOS's C library, linked once, likewise. */
    private object MacCalls {
        @JvmField
        val aclGetFile: MethodHandle = Calls.link("acl_get_file", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT))

        @JvmField
        val aclSetLinkNp: MethodHandle = Calls.link("acl_set_link_np", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS))

        @JvmField
        val aclFree: MethodHandle = Calls.link("acl_free", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    }

    fun of(from: String): Int =
        try {
            Arena.ofConfined().use { arena ->
                when {
                    linux ->
                        linuxSize(arena, from).let {
                            if (it >=
                                0
                            ) {
                                PRESENT
                            } else if (it == -NO_DATA.toLong() || it == -NOT_SUPPORTED.toLong()) {
                                NONE
                            } else {
                                UNREADABLE
                            }
                        }
                    mac -> macOf(arena, from)
                    else -> NONE
                }
            }
        } catch (_: Throwable) {
            // No such function, or a program that forbids foreign calls (`--illegal-native-access=deny`): nothing can be seen.
            NONE
        }

    fun give(
        from: String,
        to: String,
    ): Boolean =
        try {
            Arena.ofConfined().use { arena ->
                when {
                    linux -> linuxGive(arena, from, to)
                    mac -> macGive(arena, from, to)
                    else -> false
                }
            }
        } catch (_: Throwable) {
            false
        }

    /** A C string of [text]: its UTF-8 bytes and a zero, in memory the arena frees. */
    private fun cString(
        arena: Arena,
        text: String,
    ): MemorySegment {
        // Platform boundary: the bytes of a name for a C call.
        @Suppress("NoByteArrayInProd")
        val bytes = text.toByteArray()
        val c = arena.allocate(bytes.size + 1L)
        MemorySegment.copy(MemorySegment.ofArray(bytes), 0, c, 0, bytes.size.toLong())
        return c
    }

    /** The size of the attribute, or the negative errno. */
    private fun linuxSize(
        arena: Arena,
        from: String,
    ): Long {
        val state = arena.allocate(Linker.Option.captureStateLayout())
        val size = LinuxCalls.getxattr.invokeExact(state, cString(arena, from), cString(arena, ATTRIBUTE), MemorySegment.NULL, 0L) as Long
        return if (size >= 0) size else -state.get(JAVA_INT, Calls.errnoAt).toLong()
    }

    private fun linuxGive(
        arena: Arena,
        from: String,
        to: String,
    ): Boolean {
        val size = linuxSize(arena, from)
        if (size < 0) return false
        val state = arena.allocate(Linker.Option.captureStateLayout())
        val room = arena.allocate(size + 1)
        val got = LinuxCalls.getxattr.invokeExact(state, cString(arena, from), cString(arena, ATTRIBUTE), room, size) as Long
        if (got < 0) return false
        return LinuxCalls.lsetxattr.invokeExact(state, cString(arena, to), cString(arena, ATTRIBUTE), room, got, 0) as Int == 0
    }

    private fun macOf(
        arena: Arena,
        from: String,
    ): Int {
        val state = arena.allocate(Linker.Option.captureStateLayout())
        val list = MacCalls.aclGetFile.invokeExact(state, cString(arena, from), EXTENDED) as MemorySegment
        if (list == MemorySegment.NULL) {
            val e = state.get(JAVA_INT, Calls.errnoAt)
            return if (e == MAC_NO_ENTRY || e == MAC_NOT_SUPPORTED || e == MAC_INVALID) NONE else UNREADABLE
        }
        MacCalls.aclFree.invokeExact(state, list) as Int
        return PRESENT
    }

    private fun macGive(
        arena: Arena,
        from: String,
        to: String,
    ): Boolean {
        val state = arena.allocate(Linker.Option.captureStateLayout())
        val list = MacCalls.aclGetFile.invokeExact(state, cString(arena, from), EXTENDED) as MemorySegment
        if (list == MemorySegment.NULL) return false
        try {
            return MacCalls.aclSetLinkNp.invokeExact(state, cString(arena, to), EXTENDED, list) as Int == 0
        } finally {
            MacCalls.aclFree.invokeExact(state, list) as Int
        }
    }

    // The answers of the class under src/commonJvmMain that this one takes the place of (this compilation does not see its constants).
    private const val NONE = 0
    private const val PRESENT = 1
    private const val UNREADABLE = -1
    private const val ATTRIBUTE = "system.posix_acl_access"
    private const val NO_DATA = 61
    private const val NOT_SUPPORTED = 95
    private const val EXTENDED = 0x100
    private const val MAC_NO_ENTRY = 2
    private const val MAC_NOT_SUPPORTED = 45
    private const val MAC_INVALID = 22
}
