package com.ditchoom.quic

import com.ditchoom.address.BindTo
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.NotBound
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A first report that throws closes the bound listener and answers [NotBound], as the TCP bind does. */
class ObservedListenerGuardTests {
    private var closes = 0

    private fun listener(): QuicListener<QuicConnection> =
        Proxy.newProxyInstance(QuicListener::class.java.classLoader, arrayOf(QuicListener::class.java)) { self, method, args ->
            when (method.name) {
                "closeAll" -> Unit.also { closes++ }
                "toString" -> "a listener that counts its closes"
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args[0]
                else -> error("not expected: ${method.name}")
            }
        } as QuicListener<QuicConnection>

    @Test
    fun aFirstReportThatThrowsClosesTheListenerAndAnswersNotBound() =
        recordedTest {
            val answer = listener().observedOrClosed(BindTo.Ephemeral) { error("the observer threw") }
            assertEquals(1, closes)
            answer.fold({ error("no failure") }, { assertIs<NotBound>(it) })
        }
}
