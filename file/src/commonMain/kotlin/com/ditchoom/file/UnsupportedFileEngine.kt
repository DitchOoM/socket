package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Outcome

/** The engine of a platform with no file system (a browser): every call answers [FileFailure.Unsupported]. */
@ExperimentalIoApi
internal object UnsupportedFileEngine : FileEngine {
    private fun <T> no(): Outcome<T, FileFailure.Unsupported> = Outcome.failed(FileFailure.Unsupported(FileFeature.FileSystem))

    override suspend fun openRead(path: FilePath): Outcome<ReadScope, FileNotOpened> = no()

    override suspend fun openWrite(
        path: FilePath,
        create: Create,
    ): Outcome<WriteScope, FileNotOpened> = no()

    override suspend fun openReplacement(
        path: FilePath,
        of: FilePath,
    ): Outcome<WriteScope, FileNotOpened> = no()

    override suspend fun openAppend(
        path: FilePath,
        create: Create,
    ): Outcome<AppendScope, FileNotOpened> = no()

    override suspend fun metadata(path: FilePath): Outcome<FileMetadata, PathNotRead> = no()

    override suspend fun createDirectories(path: FilePath): Outcome<Unit, PathNotChanged> = no()

    override suspend fun delete(
        path: FilePath,
        missing: Missing,
    ): Outcome<Unit, PathNotChanged> = no()

    override suspend fun move(
        from: FilePath,
        to: FilePath,
    ): Outcome<Unit, PathNotChanged> = no()

    override suspend fun listEach(
        dir: FilePath,
        block: (FilePath, FileKind) -> Unit,
    ): Outcome<Unit, PathNotRead> = no()

    override suspend fun syncDirectory(
        dir: FilePath,
        durability: Durability,
    ): Outcome<Durability, DirectoryNotSynced> = no()

    override suspend fun lock(path: FilePath): Outcome<FileLock, FileNotOpened> = no()

    override fun withBufferFactory(factory: BufferFactory): FileEngine = this
}
