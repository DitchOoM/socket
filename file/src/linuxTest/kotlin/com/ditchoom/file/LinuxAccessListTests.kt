@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.file

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import platform.linux.setxattr
import platform.posix.ENOTSUP
import platform.posix.chmod
import platform.posix.errno

/**
 * The POSIX access ACL `user:65534:rw-` (and the mask, which the group bits then show), given by `setxattr` of `system.posix_acl_access`: the
 * attribute the engine copies. Needs no setfacl.
 */
class LinuxAccessListTests : PosixAccessListTests() {
    override fun giveList(path: String): ListGiven {
        check(chmod(path, 420.convert()) == 0)
        // version 2, then entries of (tag, permissions, id): user obj rw, user 65534 rw, group obj r, mask rw, other r.
        val entries = listOf(Triple(1, 6, -1), Triple(2, 6, 65534), Triple(4, 4, -1), Triple(16, 6, -1), Triple(32, 4, -1))
        return memScoped {
            val raw = allocArray<ByteVar>(4 + 8 * entries.size)

            fun put(
                at: Int,
                value: Long,
                bytes: Int,
            ) {
                for (i in 0 until bytes) raw[at + i] = ((value shr (8 * i)) and 0xFF).toByte()
            }
            put(0, 2, 4)
            entries.forEachIndexed { i, (tag, perms, id) ->
                put(4 + 8 * i, tag.toLong(), 2)
                put(6 + 8 * i, perms.toLong(), 2)
                put(8 + 8 * i, id.toLong() and 0xFFFFFFFFL, 4)
            }
            if (setxattr(path, "system.posix_acl_access", raw, (4 + 8 * entries.size).convert(), 0) == 0) {
                ListGiven.Given
            } else if (errno == ENOTSUP) {
                ListGiven.Refused("the volume keeps no access list")
            } else {
                error("setxattr failed with errno $errno")
            }
        }
    }
}
