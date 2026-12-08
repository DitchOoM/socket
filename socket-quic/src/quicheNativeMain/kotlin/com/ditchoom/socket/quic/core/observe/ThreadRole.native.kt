package com.ditchoom.socket.quic.core.observe

import kotlin.native.concurrent.ThreadLocal

@ThreadLocal
private var current: OpThread = OpThread.Caller

internal actual fun threadRole(): OpThread = current

internal actual fun markThread(role: OpThread) {
    current = role
}
