package com.ditchoom.quic.quiche.core.ready

/** Apple's client rides Network.framework's connections ([IoLane.Direct]); a link over them is a later step. */
internal actual fun clientIoOfThisProcess(): IoLane = IoLane.Direct

/** Apple's server is a dual-stack POSIX UDP socket of the core's own ([IoLane.Direct]). */
internal actual fun serverIoOfThisProcess(): IoLane = IoLane.Direct
