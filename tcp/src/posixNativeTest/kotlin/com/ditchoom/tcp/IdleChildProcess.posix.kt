@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import platform.posix.SIGKILL
import platform.posix.kill
import platform.posix.pid_tVar
import platform.posix.posix_spawn
import platform.posix.waitpid

/** posix_spawn gives the program every descriptor of ours that is not close-on-exec: the case under test. */
internal actual fun startIdleChild(): IdleChild? =
    memScoped {
        val pid = alloc<pid_tVar>()
        val argv = allocArray<CPointerVar<ByteVar>>(3)
        argv[0] = "sleep".cstr.getPointer(this)
        argv[1] = "600".cstr.getPointer(this)
        argv[2] = null
        val env = allocArray<CPointerVar<ByteVar>>(1)
        env[0] = null
        if (posix_spawn(pid.ptr, "/bin/sleep", null, null, argv, env) != 0) {
            println("no program to start here: posix_spawn refused")
            return@memScoped null
        }
        val started = pid.value
        IdleChild {
            kill(started, SIGKILL)
            waitpid(started, null, 0)
        }
    }
