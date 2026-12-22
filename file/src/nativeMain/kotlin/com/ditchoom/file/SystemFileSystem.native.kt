package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi

private val system: FileSystem by lazy { FileSystem(PosixFileEngine(newPosixLane())) }

@ExperimentalIoApi
actual val FileSystem.Companion.System: FileSystem get() = system
