@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import platform.posix.SIGKILL
import platform.posix._exit
import platform.posix.execv
import platform.posix.fork
import platform.posix.kill
import platform.posix.waitpid

/**
 * fork and exec: the program gets every descriptor of ours that is not close-on-exec, the case under test. (`posix_spawn` is not in
 * Kotlin/Native's Linux bindings.) The child calls nothing between the fork and the exec but the exec itself.
 */
internal actual fun startIdleChild(): IdleChild? =
    memScoped {
        val argv = allocArray<CPointerVar<ByteVar>>(3)
        argv[0] = "sleep".cstr.getPointer(this)
        argv[1] = "600".cstr.getPointer(this)
        argv[2] = null
        val pid = fork()
        if (pid < 0) {
            println("no program to start here: fork refused")
            return@memScoped null
        }
        if (pid == 0) {
            execv("/bin/sleep", argv)
            _exit(127)
        }
        IdleChild {
            kill(pid, SIGKILL)
            waitpid(pid, null, 0)
        }
    }
