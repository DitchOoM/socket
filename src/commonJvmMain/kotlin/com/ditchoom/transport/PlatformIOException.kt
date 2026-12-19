package com.ditchoom.transport

actual abstract class PlatformIOException actual constructor(
    cause: Throwable?,
) : java.io.IOException("", cause)
