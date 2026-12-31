@file:OptIn(ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.transport.Scopes
import com.ditchoom.transport.ServerNeverServed
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** Where a TCP server runs its handlers, and what is told of one that nobody served, on a [FakeNetwork] in virtual time. */
class ServeOnWorkersTests {
    private val at = BindTo.anyAddress(Port(7000))

    @Test
    fun aHandlerRunsOnTheConfigsWorkersWhereverServeWasCalled() =
        runTest {
            val net = FakeNetwork(this)
            val workers = StandardTestDispatcher(testScheduler, "workers")
            val ranOn = CompletableDeferred<ContinuationInterceptor?>()
            net.host("server.test") {
                launch {
                    net.bindTcp(at, ServerTls.Plaintext, config = TransportConfig.Default.withWorkers(workers)) {
                        serve { ranOn.complete(currentCoroutineContext()[ContinuationInterceptor]) }
                    }
                }
            }
            val client = launch { net.connectTcp(Dial("server.test", 7000), ClientTls.Plaintext) { ranOn.await() } }
            assertSame<Any?>(workers, ranOn.await())
            client.join()
            coroutineContext[Job]!!.children.forEach { it.cancel() }
        }

    private suspend fun TestScope.told(block: suspend TcpListener.() -> Unit): List<ServerNeverServed> {
        val net = FakeNetwork(this)
        val told = mutableListOf<ServerNeverServed>()
        val config = TransportConfig.Default.observe(Scopes.Warning, Observer { if (it is ServerNeverServed) told += it })
        net.bindTcp(at, ServerTls.Plaintext, config = config) { block() }
        runCurrent()
        return told
    }

    @Test
    fun aServerWhoseBlockForgotServeIsToldOnceWithItsPort() = runTest { assertEquals(listOf(7000), told { }.map { it.port }) }

    @Test
    fun aServerThatWasServedIsNotTold() =
        runTest {
            val told =
                told {
                    val serving = this@runTest.launch { serve { } }
                    this@runTest.runCurrent()
                    stopAccepting()
                    serving.join()
                }
            assertEquals(emptyList(), told)
        }
}
