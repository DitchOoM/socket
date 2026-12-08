package com.ditchoom.socket.quic.core.observe

/** An anonymous subclass rather than `ThreadLocal.withInitial`, which needs Android API 26 (minSdk is 24). */
private val roles: ThreadLocal<OpThread> =
    object : ThreadLocal<OpThread>() {
        override fun initialValue(): OpThread = OpThread.Caller
    }

internal actual fun threadRole(): OpThread = roles.get()

internal actual fun markThread(role: OpThread) = roles.set(role)
