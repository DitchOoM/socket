package com.ditchoom.file

import java.net.URI
import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessMode
import java.nio.file.CopyOption
import java.nio.file.DirectoryStream
import java.nio.file.FileStore
import java.nio.file.FileSystem
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.StandardCopyOption
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.attribute.UserPrincipalLookupService
import java.nio.file.spi.FileSystemProvider

/**
 * The host's real files behind a `java.nio.file` provider of the test's own, so that another program's step ([justBeforeTheMove]) comes at
 * one place in every run: after everything the code under test looked at, and right before the JDK's call that moves.
 *
 * Where the host is not Windows the atomic move does what `MoveFileEx` with its replace flag does there: a file at the target goes, whatever comes.
 */
internal class OtherProgramFileSystem(
    private val justBeforeTheMove: () -> Unit,
) : FileSystem() {
    fun path(real: Path): Path = Seen(real, this)

    private val real: FileSystem =
        java.nio.file.FileSystems
            .getDefault()
    private val provider = Provider()

    /** [path] as this file system's own; every other call is the real path's. */
    private class Seen(
        val real: Path,
        val seenIn: OtherProgramFileSystem,
    ) : Path by real {
        override fun getFileSystem(): FileSystem = seenIn

        override fun toAbsolutePath(): Path = Seen(real.toAbsolutePath(), seenIn)

        override fun getParent(): Path? = real.parent?.let { Seen(it, seenIn) }

        override fun toString(): String = real.toString()
    }

    private inner class Provider : FileSystemProvider() {
        private val host: FileSystemProvider = this@OtherProgramFileSystem.real.provider()

        private fun real(path: Path): Path = (path as Seen).real

        override fun move(
            source: Path,
            target: Path,
            vararg options: CopyOption,
        ) {
            justBeforeTheMove()
            val to = real(target)
            if (!onWindows &&
                StandardCopyOption.ATOMIC_MOVE in options &&
                Files.isRegularFile(to, LinkOption.NOFOLLOW_LINKS)
            ) {
                Files.delete(to)
            }
            host.move(real(source), to, *options)
        }

        override fun <A : BasicFileAttributes> readAttributes(
            path: Path,
            type: Class<A>,
            vararg options: LinkOption,
        ): A = host.readAttributes(real(path), type, *options)

        override fun readAttributes(
            path: Path,
            attributes: String,
            vararg options: LinkOption,
        ): Map<String, Any> = host.readAttributes(real(path), attributes, *options)

        override fun isSameFile(
            path: Path,
            path2: Path,
        ): Boolean = host.isSameFile(real(path), real(path2))

        override fun getFileStore(path: Path): FileStore = host.getFileStore(real(path))

        override fun newDirectoryStream(
            dir: Path,
            filter: DirectoryStream.Filter<in Path>,
        ): DirectoryStream<Path> = host.newDirectoryStream(real(dir), filter)

        override fun checkAccess(
            path: Path,
            vararg modes: AccessMode,
        ) = host.checkAccess(real(path), *modes)

        override fun getScheme(): String = "other-program"

        override fun newFileSystem(
            uri: URI,
            env: Map<String, *>,
        ): FileSystem = notAsked()

        override fun getFileSystem(uri: URI): FileSystem = notAsked()

        override fun getPath(uri: URI): Path = notAsked()

        override fun newByteChannel(
            path: Path,
            options: Set<OpenOption>,
            vararg attrs: FileAttribute<*>,
        ): SeekableByteChannel = notAsked()

        override fun createDirectory(
            dir: Path,
            vararg attrs: FileAttribute<*>,
        ) = notAsked()

        override fun delete(path: Path) = notAsked()

        override fun copy(
            source: Path,
            target: Path,
            vararg options: CopyOption,
        ) = notAsked()

        override fun isHidden(path: Path): Boolean = notAsked()

        override fun <V : FileAttributeView> getFileAttributeView(
            path: Path,
            type: Class<V>,
            vararg options: LinkOption,
        ): V = notAsked()

        override fun setAttribute(
            path: Path,
            attribute: String,
            value: Any?,
            vararg options: LinkOption,
        ) = notAsked()
    }

    override fun provider(): FileSystemProvider = provider

    override fun close() = notAsked()

    override fun isOpen(): Boolean = true

    override fun isReadOnly(): Boolean = false

    override fun getSeparator(): String = real.separator

    override fun getRootDirectories(): Iterable<Path> = notAsked()

    override fun getFileStores(): Iterable<FileStore> = notAsked()

    override fun supportedFileAttributeViews(): Set<String> = real.supportedFileAttributeViews()

    override fun getPath(
        first: String,
        vararg more: String,
    ): Path = Seen(real.getPath(first, *more), this)

    override fun getPathMatcher(syntaxAndPattern: String): PathMatcher = notAsked()

    override fun getUserPrincipalLookupService(): UserPrincipalLookupService = notAsked()

    override fun newWatchService(): WatchService = notAsked()
}

private fun notAsked(): Nothing = error("a move does not ask this")
