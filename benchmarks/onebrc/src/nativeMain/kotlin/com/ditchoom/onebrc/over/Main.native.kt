package com.ditchoom.onebrc.over

import platform.posix.clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds

fun main(args: Array<String>) = compare(args)

/** `clock` counts millionths on Linux and Apple. */
internal actual fun cpuTime(): Duration = clock().toLong().microseconds
