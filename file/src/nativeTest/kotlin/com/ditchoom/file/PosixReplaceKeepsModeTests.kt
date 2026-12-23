@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.file

import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.EINVAL
import platform.posix.S_IFLNK
import platform.posix.S_IFMT
import platform.posix.chmod
import platform.posix.chown
import platform.posix.errno
import platform.posix.getgroups
import platform.posix.gid_tVar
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

    override fun groupOf(path: String): Long =
        memScoped {
            val st = alloc<stat>()
            check(lstat(path, st.ptr) == 0) { "no file at $path" }
            st.st_gid.toLong()
        }

    override fun giveToAnotherGroup(path: String): Long {
        val mine = groupOf(path)
        return memScoped {
            // Ask how many groups there are first: the Apple simulators refuse a list bigger than they hold (EINVAL).
            val room = getgroups(0, null)
            if (room < 0) return@memScoped noGroupList("getgroups(0)", errno)
            val list = allocArray<gid_tVar>(room + 1)
            val count = getgroups(room + 1, list)
            if (count < 0) return@memScoped noGroupList("getgroups($room)", errno)
            for (i in 0 until count) {
                val g = list[i].toLong()
                if (g != mine) {
                    check(chown(path, UInt.MAX_VALUE, g.convert()) == 0) { "chgrp failed on $path" }
                    return@memScoped g
                }
            }
            println("theGroupIsKeptWithItsBits: this user has no second group here ($count groups), so the group is not tested")
            -1L
        }
    }

    /**
     * The Apple simulators answer EINVAL to every getgroups: they do not give the process its group list. That, and only that, is said
     * and left untested; any other refusal is an error.
     */
    private fun noGroupList(
        call: String,
        error: Int,
    ): Long {
        check(error == EINVAL) { "$call failed, errno=$error" }
        println("theGroupIsKeptWithItsBits: not tested here: $call answers EINVAL, this system lists no groups of the process")
        return -1L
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
