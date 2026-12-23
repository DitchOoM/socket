package com.ditchoom.tcp

import java.io.File

internal actual fun descriptorLimitIsReadable(): Boolean = File("/proc/self/limits").canRead()
