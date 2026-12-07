package com.ditchoom.socket

/**
 * No file descriptor was left for a new socket: [table] says whose table was full, [limit] how many descriptors this
 * process may hold. A retry cannot help until descriptors are closed or the limit is raised (`ulimit -n`).
 */
class DescriptorExhaustion(
    val table: DescriptorTable,
    val limit: DescriptorLimit,
) {
    /** One line for a log or an exception message. The fields are the API. */
    val description: String
        get() =
            when (table) {
                DescriptorTable.Process -> "this process has no file descriptor left (EMFILE; ${limit.description})"
                DescriptorTable.System -> "the system's file table is full (ENFILE; ${limit.description})"
            }

    override fun equals(other: Any?): Boolean = other is DescriptorExhaustion && other.table == table && other.limit == limit

    override fun hashCode(): Int = 31 * table.hashCode() + limit.hashCode()

    override fun toString(): String = "DescriptorExhaustion($table, $limit)"
}

/** Whose descriptor table was full. */
enum class DescriptorTable {
    /** This process reached its own limit, `RLIMIT_NOFILE`'s soft limit (`EMFILE`). */
    Process,

    /** The whole system's file table is full (`ENFILE`). */
    System,
}

/** How many descriptors this process may hold, as the platform reported it when the socket was refused. */
sealed interface DescriptorLimit {
    val description: String

    /** `RLIMIT_NOFILE`'s soft limit: [descriptors] open at once. */
    class Soft(
        val descriptors: Long,
    ) : DescriptorLimit {
        override val description: String get() = "limit $descriptors descriptors"

        override fun equals(other: Any?): Boolean = other is Soft && other.descriptors == descriptors

        override fun hashCode(): Int = descriptors.hashCode()

        override fun toString(): String = "Soft($descriptors)"
    }

    /** The platform does not expose the limit here (Node, a browser, Android without `/proc`). */
    data object Unreadable : DescriptorLimit {
        override val description: String get() = "limit not readable here"
    }
}

/** What an error number says about descriptors. A seam between socket's modules, read where an errno is mapped. */
@InternalSocketApi
sealed interface DescriptorErrno {
    /** The error was a full descriptor table; [exhaustion] carries the limit read when it was mapped. */
    class Exhausted(
        val exhaustion: DescriptorExhaustion,
    ) : DescriptorErrno

    /** Any other error. */
    data object Other : DescriptorErrno
}

/** [errno] read as a full descriptor table, with the process's limit read now. Platform errno numbering. */
@InternalSocketApi
fun descriptorErrnoOf(errno: Int): DescriptorErrno =
    when (errno) {
        platformEmfile() -> DescriptorErrno.Exhausted(DescriptorExhaustion(DescriptorTable.Process, readDescriptorLimit()))
        platformEnfile() -> DescriptorErrno.Exhausted(DescriptorExhaustion(DescriptorTable.System, readDescriptorLimit()))
        else -> DescriptorErrno.Other
    }

/** The exhaustion of [table], with the process's limit read now. */
@InternalSocketApi
fun descriptorExhaustion(table: DescriptorTable): DescriptorExhaustion = DescriptorExhaustion(table, readDescriptorLimit())

/** `RLIMIT_NOFILE`'s soft limit, read without opening a descriptor where the platform allows. */
internal expect fun readDescriptorLimit(): DescriptorLimit

/** This platform's `EMFILE`; a number no errno takes where the platform has none. */
internal expect fun platformEmfile(): Int

/** This platform's `ENFILE`; a number no errno takes where the platform has none. */
internal expect fun platformEnfile(): Int
