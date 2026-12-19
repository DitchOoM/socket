package com.ditchoom.quic.quiche.link

import com.ditchoom.quic.quiche.core.ready.NetStack

/** Kotlin/Native has no JDK: no [NetStack.Jdk] exists, so no JDK link does either. */
internal actual fun jdkLinks(stack: NetStack.Jdk): NativeLinks = stack.runtime.never()
