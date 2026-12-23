package com.ditchoom.tcp

internal actual fun descriptorLimitIsReadable(): Boolean = !System.getProperty("os.name").orEmpty().startsWith("Windows")
