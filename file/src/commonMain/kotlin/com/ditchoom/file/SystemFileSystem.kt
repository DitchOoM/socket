package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi

/**
 * The files of this machine, through the platform's own engine: `FileChannel` on a bounded lane of threads on the JVM and
 * Android, `pread`/`pwrite` on a bounded lane on Apple and Linux, `fs` on Node. One value for the process.
 *
 * Paths are handed to the system as written: an absolute path or one with `..` names what the system makes of it, and the
 * system follows symbolic links, including the last segment. [FilePath.resolve] refuses a child that climbs out of its
 * directory, but a link inside that directory still leads wherever it points; a program that serves paths a user chose
 * resolves them itself first. On a platform with no file system (a browser) every call answers
 * [FileFailure.Unsupported] with [FileFeature.FileSystem].
 */
@ExperimentalIoApi
expect val FileSystem.Companion.System: FileSystem
