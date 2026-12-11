package com.ditchoom.quic.quiche

import com.ditchoom.udp.DatagramSendError

internal actual fun withheldAccess(error: DatagramSendError): WithheldAccess = WithheldAccess.None
