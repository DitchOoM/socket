package com.ditchoom.tcp.internal.seat

internal actual open class StacklessFailure actual constructor() : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
}
