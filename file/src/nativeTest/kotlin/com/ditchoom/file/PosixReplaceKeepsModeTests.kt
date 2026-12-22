@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.file

import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.S_IFLNK
import platform.posix.S_IFMT
import platform.posix.chmod
import platform.posix.lstat
import platform.posix.stat
import platform.posix.symlink

/** `replace` keeps the old file's permissions on the native engines (Apple and Linux). */
class PosixReplaceKeepsModeTests : ReplaceKeepsModeContract() {
    override fun newDir(): String = newTempDir()

    override fun modeOf(path: String): Int =
        memScoped {
            val st = alloc<stat>()
            check(lstat(path, st.ptr) == 0) { "no file at $path" }
            st.st_mode.toInt() and 4095
        }

    override fun setMode(
        path: String,
        mode: Int,
    ) {
        check(chmod(path, mode.convert()) == 0) { "chmod failed on $path" }
    }

    override fun makeLink(
        link: String,
        target: String,
    ) {
        check(symlink(target, link) == 0) { "symlink failed at $link" }
    }

    override fun isLink(path: String): Boolean =
        memScoped {
            val st = alloc<stat>()
            lstat(path, st.ptr) == 0 && (st.st_mode.toInt() and S_IFMT.toInt()) == S_IFLNK.toInt()
        }
}
