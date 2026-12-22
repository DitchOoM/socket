package com.ditchoom.io

import java.io.File

/**
 * The JDK's own count (`UnixOperatingSystemMXBean.getMaxFileDescriptorCount`, a `getrlimit` that opens nothing), else
 * `/proc/self/limits` (Android, which has no `java.lang.management`; reading it needs a descriptor, so a process at
 * its limit reads [DescriptorLimit.Unreadable]).
 */
@InternalIoApi
actual fun readDescriptorLimit(): DescriptorLimit =
    try {
        managementLimit() ?: withSmallDiskReadPermitted { procLimit() } ?: DescriptorLimit.Unreadable
    } catch (_: Exception) {
        DescriptorLimit.Unreadable
    } catch (_: LinkageError) {
        DescriptorLimit.Unreadable
    }

/**
 * The JDK's own count where the platform has one ([managementDescriptorCount]), null where it has none (Android, Windows, a
 * runtime image without `jdk.management`), which then reads [procLimit].
 */
private fun managementLimit(): DescriptorLimit? =
    when (val count = managementDescriptorCount()) {
        is ManagementCount.Of -> if (count.max > 0) DescriptorLimit.Soft(count.max) else null
        ManagementCount.NoBean -> null
    }

/** What the platform's operating-system bean says: a count, or that this host has no such bean. */
internal sealed interface ManagementCount {
    class Of(
        val max: Long,
    ) : ManagementCount

    data object NoBean : ManagementCount
}

/** `UnixOperatingSystemMXBean.getMaxFileDescriptorCount`, or [ManagementCount.NoBean]. A platform call, not a lookup. */
internal expect fun managementDescriptorCount(): ManagementCount

private fun procLimit(): DescriptorLimit? {
    val line =
        File("/proc/self/limits").takeIf { it.canRead() }?.readLines()?.firstOrNull { it.startsWith("Max open files") } ?: return null
    val soft =
        line
            .removePrefix("Max open files")
            .trim()
            .split(Regex("\\s+"))
            .firstOrNull()
            ?.toLongOrNull() ?: return null
    return DescriptorLimit.Soft(soft)
}

/** Runs [block], a read of one small kernel file, where a StrictMode that forbids disk reads on this thread would not count it. */
internal expect inline fun <T> withSmallDiskReadPermitted(block: () -> T): T

/** The JDK raises the soft limit to the hard one at start (`-XX:+MaxFDLimit`, on by default), so there is nothing to raise. */
@InternalIoApi
actual fun raiseDescriptorLimit(): DescriptorRaise = DescriptorRaise.NotOurs

/** The second column of `/proc/self/limits`' "Max open files" line; Darwin and Windows have no such file. */
@InternalIoApi
actual fun readDescriptorCeiling(): DescriptorCeiling =
    try {
        val line =
            withSmallDiskReadPermitted {
                File("/proc/self/limits").takeIf { it.canRead() }?.readLines()?.firstOrNull { it.startsWith("Max open files") }
            }
        val column =
            line
                ?.removePrefix("Max open files")
                ?.trim()
                ?.split(Regex("\\s+"))
                ?.getOrNull(1)
        when {
            column == null -> DescriptorCeiling.Unreadable
            column == "unlimited" -> DescriptorCeiling.Unlimited
            else -> column.toLongOrNull()?.let { DescriptorCeiling.Bounded(it) } ?: DescriptorCeiling.Unreadable
        }
    } catch (_: Exception) {
        DescriptorCeiling.Unreadable
    }

/** The number the JDK's host gives `EMFILE`: Linux, Android and Darwin share 24; Winsock's `WSAEMFILE` is 10024. */
internal actual fun platformEmfile(): Int = if (isWindows) 10024 else 24

/** `ENFILE`: 23 on Linux, Android and Darwin; Winsock has none. */
internal actual fun platformEnfile(): Int = if (isWindows) Int.MIN_VALUE else 23

private val isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")

/**
 * [thrown] (or a cause) read as a full descriptor table. The JDK hands over strerror's phrase, not the number:
 * "Too many open files in system" (`ENFILE`) contains "Too many open files" (`EMFILE`), so it is matched first.
 */
@InternalIoApi
fun descriptorErrnoOf(thrown: Throwable): DescriptorErrno {
    var at: Throwable? = thrown
    var depth = 0
    while (at != null && depth < MAX_CAUSE_DEPTH) {
        val message = at.message.orEmpty()
        when {
            message.contains(SYSTEM_TABLE_FULL) -> return DescriptorErrno.Exhausted(descriptorExhaustion(DescriptorTable.System))
            message.contains(PROCESS_TABLE_FULL) -> return DescriptorErrno.Exhausted(descriptorExhaustion(DescriptorTable.Process))
        }
        at = at.cause
        depth++
    }
    return DescriptorErrno.Other
}

private const val SYSTEM_TABLE_FULL = "Too many open files in system"
private const val PROCESS_TABLE_FULL = "Too many open files"
private const val MAX_CAUSE_DEPTH = 8

/**
 * [thrown] (or a cause) read as a full descriptor table through [errnos], the process's own libc texts: the errno is exact in any
 * language. Only a host with no such table ([JdkErrnoTable.NotLocalized], or [JdkErrnoTable.Unavailable] where natives did not load)
 * falls back to the English words of [descriptorErrnoOf]; a table that read the message and found no errno of ours says [DescriptorErrno.Other].
 */
@InternalIoApi
fun descriptorErrnoOf(
    thrown: Throwable,
    errnos: JdkErrnoTable,
): DescriptorErrno {
    if (errnos !is JdkErrnoTable.Built) return descriptorErrnoOf(thrown)
    for (cause in generateSequence(thrown) { it.cause }.take(MAX_CAUSE_DEPTH)) {
        val errno = errnos.errnoOf(cause.message.orEmpty())
        // A Built table numbers its errnos the way Linux does (JdkErrnoTable.LINUX_ERRNOS), whatever host reads it: not the
        // host's own Winsock numbering that descriptorErrnoOf(Int) reads.
        when (errno) {
            JdkErrnoTable.EMFILE -> return DescriptorErrno.Exhausted(descriptorExhaustion(DescriptorTable.Process))
            JdkErrnoTable.ENFILE -> return DescriptorErrno.Exhausted(descriptorExhaustion(DescriptorTable.System))
            JdkErrnoTable.NO_ERRNO -> Unit
            else -> return DescriptorErrno.Other
        }
    }
    return DescriptorErrno.Other
}
