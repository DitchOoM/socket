@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.sansio

import kotlinx.cinterop.toKString
import platform.posix.getenv

internal actual fun runsOnCi(): Boolean = ciValueMeansCi(getenv("CI").let { value -> if (value == null) "" else value.toKString() })
