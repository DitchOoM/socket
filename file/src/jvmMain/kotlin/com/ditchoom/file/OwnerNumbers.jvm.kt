package com.ditchoom.file

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributes

internal actual fun whoOwns(
    p: Path,
    follow: Boolean,
): Who {
    val options = if (follow) emptyArray() else arrayOf(LinkOption.NOFOLLOW_LINKS)
    if (p.fileSystem.supportedFileAttributeViews().contains("unix")) {
        val read = Files.readAttributes(p, "unix:uid,gid", *options)
        return Who.Numbers(read["uid"] as Int, read["gid"] as Int)
    }
    val attributes = Files.readAttributes(p, PosixFileAttributes::class.java, *options)
    return Who.Names(attributes.owner(), attributes.group())
}

internal actual fun giveOwner(
    p: Path,
    uid: Int,
) {
    Files.setAttribute(p, "unix:uid", uid, LinkOption.NOFOLLOW_LINKS)
}

internal actual fun giveGroup(
    p: Path,
    gid: Int,
) {
    Files.setAttribute(p, "unix:gid", gid, LinkOption.NOFOLLOW_LINKS)
}
