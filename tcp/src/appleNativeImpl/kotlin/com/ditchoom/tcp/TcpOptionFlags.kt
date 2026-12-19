package com.ditchoom.tcp


/** Whether [TcpOption.NoDelay] is asked for: one reading, for the dialled connection and the listener alike. */
internal val TcpOptions.noDelay: Boolean get() = TcpOption.NoDelay in enabled

/** Whether [TcpOption.KeepAlive] is asked for. */
internal val TcpOptions.keepAlive: Boolean get() = TcpOption.KeepAlive in enabled
