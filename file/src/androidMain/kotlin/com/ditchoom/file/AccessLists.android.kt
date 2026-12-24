package com.ditchoom.file

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants

/** Android 8 and later (this module's minimum is 9) read and set the POSIX access ACL as the attribute `system.posix_acl_access`. */
internal actual object AccessLists {
    private const val NAME = "system.posix_acl_access"

    actual fun of(from: String): Int =
        try {
            // Platform boundary: android.system.Os answers the attribute as a byte[].
            @Suppress("NoByteArrayInProd")
            val list = Os.getxattr(from, NAME)
            if (list.isEmpty()) NONE else PRESENT
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENODATA || e.errno == OsConstants.ENOTSUP) NONE else UNREADABLE
        }

    actual fun give(
        from: String,
        to: String,
    ): Boolean =
        try {
            // Platform boundary: android.system.Os takes the attribute as a byte[].
            @Suppress("NoByteArrayInProd")
            val list = Os.getxattr(from, NAME)
            Os.setxattr(to, NAME, list, 0)
            true
        } catch (e: ErrnoException) {
            false
        }
}
