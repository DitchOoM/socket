package com.ditchoom.socket.internal.seat

internal actual open class StacklessFailure actual constructor() : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
}
