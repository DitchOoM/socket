package com.ditchoom.tcp

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.isNodeJs

@OptIn(InternalSocketApi::class)
internal actual val hostLetsAnyoneListenBelow1024OnEveryAddress: Boolean =
    isNodeJs && js("process.platform").unsafeCast<String>().let { it == "darwin" || it == "win32" }
