package com.ditchoom.socket.nio.seat

internal actual open class StacklessFailure actual constructor() : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
}
