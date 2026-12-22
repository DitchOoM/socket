package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi

private val system: FileSystem by lazy { FileSystem(UnsupportedFileEngine) }

/** A wasm module has no file system of its own: every call answers [FileFailure.Unsupported]. */
@ExperimentalIoApi
actual val FileSystem.Companion.System: FileSystem get() = system
