package com.ditchoom.file

import android.system.ErrnoException
import android.system.Os
import java.io.IOException
import java.nio.file.Path

internal actual fun whoOwns(
    p: Path,
    follow: Boolean,
): Who =
    try {
        val stat = if (follow) Os.stat(p.toString()) else Os.lstat(p.toString())
        Who.Numbers(stat.st_uid, stat.st_gid)
    } catch (e: ErrnoException) {
        throw IOException(e.message, e)
    }

internal actual fun giveOwner(
    p: Path,
    uid: Int,
) = chown(p, uid, -1)

internal actual fun giveGroup(
    p: Path,
    gid: Int,
) = chown(p, -1, gid)

// -1 leaves the one it is given for as it is.
private fun chown(
    p: Path,
    uid: Int,
    gid: Int,
) {
    try {
        Os.lchown(p.toString(), uid, gid)
    } catch (e: ErrnoException) {
        throw IOException(e.message, e)
    }
}
