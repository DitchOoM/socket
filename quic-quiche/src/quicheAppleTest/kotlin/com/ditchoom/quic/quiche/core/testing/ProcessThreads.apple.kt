@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche.core.testing

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.rawValue
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.darwin.KERN_SUCCESS
import platform.darwin.mach_msg_type_number_tVar
import platform.darwin.mach_port_deallocate
import platform.darwin.mach_task_self_
import platform.darwin.task_threads
import platform.darwin.thread_act_array_tVar
import platform.darwin.thread_act_tVar
import platform.darwin.vm_deallocate
import platform.posix.pthread_from_mach_thread_np
import platform.posix.pthread_getname_np
import platform.posix.pthread_threadid_np

/** Mach's list of this task's threads, each by its system-wide id and its pthread name, less one that ended before it was asked; the ports and the list are given back. */
internal actual fun processThreads(): List<ProcessThread> =
    memScoped {
        val list = alloc<thread_act_array_tVar>()
        val count = alloc<mach_msg_type_number_tVar>()
        check(task_threads(mach_task_self_, list.ptr, count.ptr) == KERN_SUCCESS) { "task_threads failed" }
        val threads = count.value.toInt()
        val ports = list.value ?: error("task_threads gave no list")
        val name = allocArray<ByteVar>(NAME)
        val id = alloc<ULongVar>()
        val found = ArrayList<ProcessThread>(threads)
        for (i in 0 until threads) {
            val thread = pthread_from_mach_thread_np(ports[i]) ?: continue
            if (pthread_threadid_np(thread, id.ptr) != 0) continue
            name[0] = 0.toByte()
            pthread_getname_np(thread, name, NAME.toULong())
            found += ProcessThread(id.value, name.toKString())
        }
        for (i in 0 until threads) mach_port_deallocate(mach_task_self_, ports[i])
        vm_deallocate(mach_task_self_, ports.rawValue.toLong().toULong(), (threads * sizeOf<thread_act_tVar>()).toULong())
        found
    }

private const val NAME = 64
