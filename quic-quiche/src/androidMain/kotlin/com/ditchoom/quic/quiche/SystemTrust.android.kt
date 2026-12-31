package com.ditchoom.quic.quiche

import com.ditchoom.transport.tls.AskAsConscrypt
import com.ditchoom.transport.tls.defaultTrustManagers
import com.ditchoom.transport.tls.trustManagerJudge

/** Android's own trust manager, asked with the server's name. */
internal actual val systemTrust: SystemTrust =
    SystemTrust.Judge(PlatformChainTrust.AfterHandshake(trustManagerJudge(KEY_EXCHANGE, AskAsConscrypt, ::defaultTrustManagers)))

/** TLS 1.3 names no key exchange in its cipher suite; Conscrypt gives a trust manager this word for it. */
private const val KEY_EXCHANGE = "GENERIC"
