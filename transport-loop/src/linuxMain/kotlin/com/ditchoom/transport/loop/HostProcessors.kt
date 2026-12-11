@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.transport.loop

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import platform.posix._SC_NPROCESSORS_ONLN
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.sysconf

/** What a cgroup v2 `cpu.max` file allows: every CPU, or a whole number of them. */
internal sealed interface CpuQuota {
    data object Unlimited : CpuQuota

    data class Limited(
        val cpus: Int,
    ) : CpuQuota
}

/**
 * The CPUs a `cpu.max` file's contents (`"<quota> <period>"` or `"max <period>"`) allow, rounded up. Anything
 * that is not two positive numbers, or has `max` as the quota, allows every CPU.
 */
internal fun cpuQuotaOf(cpuMax: String): CpuQuota {
    val fields = cpuMax.trim().split(' ', '\t').filter { it.isNotEmpty() }
    if (fields.size != 2) return CpuQuota.Unlimited
    val quota = fields[0].toLongOrNull() ?: return CpuQuota.Unlimited
    val period = fields[1].toLongOrNull() ?: return CpuQuota.Unlimited
    if (quota <= 0 || period <= 0) return CpuQuota.Unlimited
    return CpuQuota.Limited(((quota + period - 1) / period).coerceIn(1, Int.MAX_VALUE.toLong()).toInt())
}

/**
 * The CPUs in `/proc/<pid>/status` `Cpus_allowed_list` (the process's affinity, as `"0-3,8"`), or 0 when
 * the file has no such line or it does not parse.
 */
internal fun cpusAllowedIn(procStatus: String): Int {
    val list = procStatus.lineSequence().firstOrNull { it.startsWith("Cpus_allowed_list:") } ?: return 0
    var count = 0
    for (part in list.substringAfter(':').trim().split(',')) {
        val bounds = part.trim().split('-')
        val first = bounds.firstOrNull()?.toIntOrNull() ?: return 0
        val last = if (bounds.size == 1) first else bounds.getOrNull(1)?.toIntOrNull() ?: return 0
        if (bounds.size > 2 || last < first) return 0
        count += last - first + 1
    }
    return count
}

/**
 * The CPUs this process can use: the smallest of the online CPUs, its [affinity] (0 when unknown) and its
 * cgroup [quota].
 */
internal fun processorsAvailable(
    online: Int,
    affinity: Int,
    quota: CpuQuota,
): Int {
    val byQuota = if (quota is CpuQuota.Limited) minOf(online, quota.cpus) else online
    val byAffinity = if (affinity > 0) minOf(byQuota, affinity) else byQuota
    return byAffinity.coerceAtLeast(1)
}

private const val CPU_MAX_PATH = "/sys/fs/cgroup/cpu.max"
private const val PROC_STATUS_PATH = "/proc/self/status"
private const val MAX_FILE_BYTES = 16 * 1024

/** A small text file's contents, or "" when it cannot be opened (missing file, no cgroup v2). */
private fun readSmallFile(path: String): String {
    val file = fopen(path, "r") ?: return ""
    try {
        return memScoped {
            val buffer = allocArray<ByteVar>(MAX_FILE_BYTES + 1)
            val read = fread(buffer, 1.convert(), MAX_FILE_BYTES.convert(), file).toInt()
            buffer[read.coerceAtLeast(0)] = 0
            buffer.toKString()
        }
    } finally {
        fclose(file)
    }
}

internal fun hostProcessorsAvailable(): Int {
    val online = sysconf(_SC_NPROCESSORS_ONLN).toInt().coerceAtLeast(1)
    return processorsAvailable(
        online,
        cpusAllowedIn(readSmallFile(PROC_STATUS_PATH)),
        cpuQuotaOf(readSmallFile(CPU_MAX_PATH)),
    )
}
