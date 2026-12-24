@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.file

import kotlinx.cinterop.convert
import platform.posix.chmod
import platform.posix.system

/** The extended ACL of a Mac, given as `chmod +a` gives it. */
class MacAccessListTests : PosixAccessListTests() {
    override fun giveList(path: String): ListGiven {
        check(chmod(path, 420.convert()) == 0)
        return if (system("/bin/chmod +a 'group:everyone deny read' '$path' 2>/dev/null") == 0) {
            ListGiven.Given
        } else {
            ListGiven.Refused("chmod +a failed")
        }
    }
}
