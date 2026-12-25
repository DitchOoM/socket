package com.ditchoom.tcp

/** Whether [TcpOption.KeepAlive] is asked for. */
internal val TcpOptions.keepAlive: Boolean get() = TcpOption.KeepAlive in enabled
