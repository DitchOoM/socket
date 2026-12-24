package com.ditchoom.file

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.GroupPrincipal
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.UserPrincipal

/**
 * What a replace keeps of the old file on the JVM and Android: the nine bits, the owner and the group where the volume has POSIX
 * permissions, or the access list where it has only that (Windows).
 *
 * What the JDK can see: on Linux and macOS it offers no view of POSIX or macOS access lists (the `user` attribute view reaches
 * `user.*` attributes only), so an access list on the old file is neither detected nor copied there; the nine bits it shows (on Linux
 * the group bits are the list's mask) are what is kept. The native engines copy and refuse where they can read the list.
 */
internal sealed interface Access {
    class Posix(
        val permissions: Set<PosixFilePermission>,
        val who: Who,
    ) : Access

    class Acl(
        val entries: List<AclEntry>,
    ) : Access
}

/**
 * Who owns a file, by the numbers the kernel keeps where this platform can read and set them (the JDK's `unix` view, `android.system.Os`), else by
 * the JDK's principals. A principal's name is looked up in the system's user and group databases (several files opened and read each time);
 * a number is not.
 */
internal sealed interface Who {
    class Numbers(
        val uid: Int,
        val gid: Int,
    ) : Who

    class Names(
        val owner: UserPrincipal,
        val group: GroupPrincipal,
    ) : Who
}

/** Who owns the file at [p] (a link is not followed unless [follow]): as numbers where this platform can tell them so, else by principals. */
internal expect fun whoOwns(
    p: Path,
    follow: Boolean,
): Who

/** Gives the file at [p] (a link is not followed) the owner [uid]; a refusal is an [IOException]. */
internal expect fun giveOwner(
    p: Path,
    uid: Int,
)

/** Gives the file at [p] (a link is not followed) the group [gid]; a refusal is an [IOException]. */
internal expect fun giveGroup(
    p: Path,
    gid: Int,
)

internal fun PosixFilePermission.isOwnerBit(): Boolean = name.startsWith("OWNER")

internal fun PosixFilePermission.isGroupBit(): Boolean = name.startsWith("GROUP")

internal fun PosixFilePermission.isOthersBit(): Boolean = name.startsWith("OTHERS")

/** The nine bits of [permissions] as a mode (0777). */
internal fun modeOf(permissions: Set<PosixFilePermission>): Int =
    PosixFilePermission.entries.filter { it in permissions }.sumOf {
        256 shr
            it.ordinal
    }

/** The permissions of the nine bits of [mode]. */
internal fun permissionsOf(mode: Int): Set<PosixFilePermission> =
    PosixFilePermission.entries.filterTo(HashSet()) {
        mode and
            (256 shr it.ordinal) !=
            0
    }

/**
 * Gives the new file at [p], which this process just created and holds open, the owner, group and bits of the old file, in this order:
 * owner, group, then the bits (it was made with the owner's bits alone, so it is never wider than the old file at any moment). It asks for
 * a change only where the file differs and judges the answer by what the file has afterwards, so a volume that keeps no real owners or
 * bits (vfat, SMB, shared storage) works as long as the file is not wider than the old one was: an owner that cannot be kept, or bits
 * wider than asked, are [AccessDeniedException]; a group that cannot be kept leaves the group's bits out and cuts the others' to what the
 * group had ([bitsWithoutGroup]).
 *
 * Every call is by name, and a name can be taken and given to another file by whoever may write the directory. What the JDK allows is
 * done: the views do not follow links (older JDKs then refuse a link in setPermissions; JDK 25 was seen to follow it, so the name is read
 * again right before the change), and the file at the name must be the file that was created ([first], read right after the creation, and
 * its file key read again after each step). What remains is a regular file swapped in between a check and the next change; the
 * directory's sticky bit (a shared temporary directory has it) stops that for another user, and the JDK has no way to change
 * a channel's own file.
 */
internal fun settleAccess(
    p: Path,
    first: PosixFileAttributes,
    access: Access.Posix,
    old: String,
) {
    val key = "${first.fileKey()}"
    val view =
        java.nio.file.Files
            .getFileAttributeView(p, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)

    fun attributes(): PosixFileAttributes =
        view.readAttributes().also { if (!it.isRegularFile || "${it.fileKey()}" != key) throw AccessDeniedException(old) }

    // What was read of the name right after the creation is the file that was created; it is judged as every later read is.
    if (!first.isRegularFile) throw AccessDeniedException(old)
    var now = first
    val who = access.who
    val groupKept =
        when (val who = access.who) {
            is Who.Numbers -> {
                fun numbers(): Who.Numbers =
                    when (val now = whoOwns(p, follow = false)) {
                        is Who.Numbers -> now
                        is Who.Names -> throw AccessDeniedException(old)
                    }
                var ids = numbers()
                if (ids.uid != who.uid) {
                    try {
                        giveOwner(p, who.uid)
                    } catch (e: IOException) {
                        // judged below
                    }
                    now = attributes()
                    ids = numbers()
                    if (ids.uid != who.uid) throw AccessDeniedException(old)
                }
                if (ids.gid != who.gid) {
                    try {
                        giveGroup(p, who.gid)
                    } catch (e: IOException) {
                        // judged below
                    }
                    now = attributes()
                    ids = numbers()
                }
                ids.gid == who.gid
            }
            is Who.Names -> {
                if (now.owner() != who.owner) {
                    try {
                        view.setOwner(who.owner)
                    } catch (e: IOException) {
                        // judged below
                    }
                    now = attributes()
                    if (now.owner() != who.owner) throw AccessDeniedException(old)
                }
                if (now.group() != who.group) {
                    try {
                        view.setGroup(who.group)
                    } catch (e: IOException) {
                        // judged below
                    }
                    now = attributes()
                }
                now.group() == who.group
            }
        }
    // An access list names more than the nine bits do: it is copied (with the group kept, whose entry it holds) or the replace is refused,
    // never dropped, since the new file would be open to people the old one shut out. Only where this process can ask (see [AccessLists]).
    val list = AccessLists.of(old)
    if (list == UNREADABLE || (list == PRESENT && !groupKept)) throw AccessDeniedException(old)
    if (list == PRESENT) {
        if (!AccessLists.give(old, p.toString())) throw AccessDeniedException(old)
        now = attributes()
    }
    val oldMode = modeOf(access.permissions)
    val want = permissionsOf(if (groupKept) oldMode else bitsWithoutGroup(oldMode))
    if (now.permissions() != want) {
        // The JDK's setPermissions with NOFOLLOW_LINKS refused a link on JDK 21 on Linux but followed it on JDK 25 (Linux and macOS): the name is
        // looked at again right before the change, so a link put there is seen whatever the JDK does with it.
        attributes()
        try {
            view.setPermissions(want)
        } catch (e: IOException) {
            // judged below
        }
        now = attributes()
    }
    if (!want.containsAll(now.permissions())) throw AccessDeniedException(old)
}

/** Gives the new file at [p] the access list [acl] of the old one where it differs; a list that cannot be set is [AccessDeniedException]. */
internal fun settleAcl(
    p: Path,
    acl: Access.Acl,
    old: String,
) {
    val view =
        java.nio.file.Files
            .getFileAttributeView(p, AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
            ?: throw AccessDeniedException(old)
    try {
        if (view.acl != acl.entries) view.acl = acl.entries
    } catch (e: IOException) {
        throw AccessDeniedException(old)
    }
}

/**
 * The access list (POSIX access ACL on Linux, extended ACL on macOS) of a file, which the JDK has no view of. Where this process can ask
 * (Android 8+ by `android.system.Os`, JDK 21+ by foreign calls in `META-INF/versions/21`) a list on the old file is seen and copied; on
 * JDK 17 and below [of] answers [NONE] always, since nothing there can ask.
 */
internal expect object AccessLists {
    /** [NONE], [PRESENT] or [UNREADABLE] (it could not be asked, for a reason the system gave) for the file at [from]. */
    fun of(from: String): Int

    /** Sets the list of the file at [from] on the file at [to] (never following a link there where the system has a call for it). */
    fun give(
        from: String,
        to: String,
    ): Boolean
}

internal const val NONE: Int = 0
internal const val PRESENT: Int = 1
internal const val UNREADABLE: Int = -1
