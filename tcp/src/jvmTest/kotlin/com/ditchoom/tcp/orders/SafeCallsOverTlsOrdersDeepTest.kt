@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp.orders

import com.ditchoom.sansio.testkit.orders.Effort
import com.ditchoom.sansio.testkit.orders.everyOrder
import org.conscrypt.Conscrypt
import kotlin.test.Test

/** [SafeCallsOverTlsOrdersTest] with more orders than a test run has time for: `:tcp:ordersDeepTest`. */
class SafeCallsOverTlsOrdersDeepTest {
    private fun every(kind: TlsKind) =
        everyOrder(Effort.Default.withRuns(5_000).withSamples(1_000), SafeCallsOverTlsOrdersTest().world(kind)).let { }

    @Test
    fun onTls12() = every(TlsKind("TLSv1.2"))

    @Test
    fun onTls13() = every(TlsKind("TLSv1.3"))

    @Test
    fun onConscrypt() = every(TlsKind("TLSv1.3", Conscrypt.newProvider()))
}
