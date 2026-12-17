package com.ditchoom.quic.quiche

import com.ditchoom.quic.quiche.core.ready.SetupLaneProof
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions

/**
 * The system property naming the directory the PEM hand-off files are made in, read at every call. Unset, they are made in the
 * temp directory, as before. A process that must not share that directory with another (two test processes on one machine) sets
 * it to a directory of its own; `java.io.tmpdir` itself cannot be changed after the JDK has read it.
 */
internal const val PEM_DIRECTORY_PROPERTY = "ditchoom.quic.pemDirectory"

private fun createPemFile(
    prefix: String,
    vararg attributes: FileAttribute<*>,
): Path {
    val directory = System.getProperty(PEM_DIRECTORY_PROPERTY)?.takeIf { it.isNotEmpty() }?.let { Path.of(it) }
    return if (directory == null) {
        Files.createTempFile(prefix, ".pem", *attributes)
    } else {
        Files.createTempFile(directory, prefix, ".pem", *attributes)
    }
}

/**
 * An empty `.pem` temp file only its owner can read or write: `rw-------` set at creation on POSIX, and on
 * an ACL file system (Windows) an ACL holding one entry that grants the owner everything, replacing the
 * entries inherited from the temp directory before any byte is written.
 */
internal actual fun SetupLaneProof.createOwnerOnlyTempFile(prefix: String): File {
    val views = FileSystems.getDefault().supportedFileAttributeViews()
    if ("posix" in views) {
        val ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        return createPemFile(prefix, ownerOnly).toFile()
    }
    val path = createPemFile(prefix)
    val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
    acl.acl =
        listOf(
            AclEntry
                .newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(acl.owner)
                .setPermissions(AclEntryPermission.entries.toSet())
                .build(),
        )
    return path.toFile()
}
