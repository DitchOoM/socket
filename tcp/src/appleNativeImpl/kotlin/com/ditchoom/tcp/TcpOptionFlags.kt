package com.ditchoom.tcp

import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.TcpOption

/** Whether [TcpOption.NoDelay] is asked for: one reading, for the dialled connection and the listener alike. */
internal val IoTuning.noDelay: Boolean get() = TcpOption.NoDelay in options

/** Whether [TcpOption.KeepAlive] is asked for. */
internal val IoTuning.keepAlive: Boolean get() = TcpOption.KeepAlive in options
