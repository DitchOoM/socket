package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.transport.tls.X509PinFields
import com.ditchoom.transport.tls.appleSystemJudge
import com.ditchoom.transport.tls.parsePinnedLeafFieldsDer

/** SecTrust, after the handshake, on every Apple system alike. It hands out no list of roots, so BoringSSL never checks a chain against the system's. */
internal actual val nativeSystemTrust: NativeSystemTrust =
    NativeSystemTrust.Judge(PlatformChainTrust.AfterHandshake(appleSystemJudge))

/** Apple has no native X.509 reader usable on every supported OS version; the shared DER walk reads the fields. */
internal actual fun parsePinnedLeafFieldsHere(der: ReadBuffer): X509PinFields? = parsePinnedLeafFieldsDer(der)
