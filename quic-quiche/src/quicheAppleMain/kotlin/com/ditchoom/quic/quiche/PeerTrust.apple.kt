package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.quic.X509PinFields

/** SecTrust, after the handshake, on every Apple system alike. It hands out no list of roots, so BoringSSL never checks a chain against the system's. */
internal actual val nativeSystemTrust: NativeSystemTrust = NativeSystemTrust.Judge(appleSystemChainTrust)

/** Apple has no native X.509 reader usable on every supported OS version; the shared DER walk reads the fields. */
internal actual fun parsePinnedLeafFieldsHere(der: ReadBuffer): X509PinFields? = parsePinnedLeafFieldsDer(der)
