@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.udp

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import platform.posix.FD_CLOEXEC
import platform.posix.F_SETFD
import platform.posix.SIGKILL
import platform.posix._exit
import platform.posix.close
import platform.posix.execv
import platform.posix.fcntl
import platform.posix.fork
import platform.posix.kill
import platform.posix.pipe
import platform.posix.read
import platform.posix.waitpid

/**
 * fork and exec, returning once the exec ran: the program gets every descriptor of ours that is not close-on-exec, the case under
 * test. (`posix_spawn` is not in Kotlin/Native's Linux bindings.) The child calls nothing between the fork and the exec but the exec.
 */
internal actual fun startIdleChild(): IdleChild? =
    memScoped {
        val argv = allocArray<CPointerVar<ByteVar>>(3)
        argv[0] = "sleep".cstr.getPointer(this)
        argv[1] = "600".cstr.getPointer(this)
        argv[2] = null
        // The child is the program only once its exec ran: until then it holds a copy of every descriptor, close-on-exec or not. A
        // pipe whose write end is close-on-exec ends for the parent exactly when the exec has run (the child's copy of that end closes).
        val ends = allocArray<IntVar>(2)
        if (pipe(ends) != 0) return@memScoped null
        fcntl(ends[1], F_SETFD, FD_CLOEXEC)
        val pid = fork()
        if (pid < 0) {
            println("no program to start here: fork refused")
            close(ends[0])
            close(ends[1])
            return@memScoped null
        }
        if (pid == 0) {
            execv("/bin/sleep", argv)
            _exit(127)
        }
        close(ends[1])
        val byte = allocArray<ByteVar>(1)
        read(ends[0], byte, 1.convert()) // 0: the exec ran (or failed, and the child ended)
        close(ends[0])
        IdleChild {
            kill(pid, SIGKILL)
            waitpid(pid, null, 0)
        }
    }
