package com.ditchoom.quic.quiche.core.ready

/** Apple's client rides Network.framework's connections ([ClientIo.Direct]); a link over them is a later step. */
internal actual fun clientIoOfThisProcess(): ClientIo = ClientIo.Direct
