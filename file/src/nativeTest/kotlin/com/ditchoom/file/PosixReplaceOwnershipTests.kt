@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.file

import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.closedir
import platform.posix.getenv
import platform.posix.lstat
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.stat

/** `replace` and ownership on the native engines; see [ReplaceOwnershipContract] for how a case is set up. */
class PosixReplaceOwnershipTests : ReplaceOwnershipContract() {
    override fun env(name: String): String = getenv(name)?.toKString().orEmpty()

    override fun ownershipOf(path: String): Triple<Long, Long, Int> =
        memScoped {
            val st = alloc<stat>()
            check(lstat(path, st.ptr) == 0) { "no file at $path" }
            Triple(st.st_uid.toLong(), st.st_gid.toLong(), st.st_mode.toInt() and 511)
        }

    override fun namesIn(dir: String): List<String> {
        val d = opendir(dir) ?: error("no folder $dir")
        val names = ArrayList<String>()
        while (true) {
            val entry = readdir(d) ?: break
            val name = entry.pointed.d_name.toKString()
            if (name != "." && name != "..") names += name
        }
        closedir(d)
        return names
    }
}
