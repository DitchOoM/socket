package com.ditchoom.quic.quiche

import com.ditchoom.io.datagram.DatagramSendError

internal actual fun withheldAccess(error: DatagramSendError): WithheldAccess = WithheldAccess.None
