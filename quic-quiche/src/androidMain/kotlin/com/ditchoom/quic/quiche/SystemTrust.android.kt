package com.ditchoom.quic.quiche

import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.tls.AskAsConscrypt
import com.ditchoom.transport.tls.defaultTrustManagers
import com.ditchoom.transport.tls.eitherTrusts
import com.ditchoom.transport.tls.trustManagerJudge
import com.ditchoom.transport.tls.trustManagersOver

/** Android's own trust manager, asked with the server's name. */
internal actual val systemTrust: SystemTrust =
    SystemTrust.Judge { own, hostname ->
        if (own.isEmpty()) {
            trustManagerJudge(KEY_EXCHANGE, AskAsConscrypt, hostname, managers = ::defaultTrustManagers)
        } else {
            val used = TrustStoreUsed.SystemAndSupplied
            eitherTrusts(
                trustManagerJudge(KEY_EXCHANGE, AskAsConscrypt, hostname, used, ::defaultTrustManagers),
                trustManagerJudge(KEY_EXCHANGE, AskAsConscrypt, hostname, used) { trustManagersOver(own) },
            )
        }
    }

/** TLS 1.3 names no key exchange in its cipher suite; Conscrypt gives a trust manager this word for it. */
private const val KEY_EXCHANGE = "GENERIC"
