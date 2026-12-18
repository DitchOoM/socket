package com.ditchoom.tcp

import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.TcpOption

/** Whether [TcpOption.KeepAlive] is asked for. */
internal val IoTuning.keepAlive: Boolean get() = TcpOption.KeepAlive in options
