package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TlsFault
import com.ditchoom.trusttable.CertificateCheckTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** Which checks this platform's TLS over TCP cannot make yet. The list gets shorter with each engine and is empty before a release. */
class NotBuiltYetTests {
    private val onTheList: List<String> =
        when (checksBuilt) {
            ChecksBuilt.All -> emptyList()
            ChecksBuilt.SystemRootsAlone ->
                CertificateCheckTable.rows().map { it.name } - setOf("the system's roots", "nothing")
        }

    /** What is on the list says so before it dials: nothing listens at port 1, and the answer is never that. */
    @Test
    fun whatIsNotBuiltSaysSoAndNothingElseDoes() =
        runTestNoTimeSkipping {
            val said =
                CertificateCheckTable.rows().filter { row ->
                    val why =
                        connectTcp(Dial("127.0.0.1", 1), anyNameIsLoopback(TlsConfig.Default.withCertificateCheck(row.check))) { }
                            .fold({ fail("something listens at port 1") }, { it })
                    why is NotOpened.BadSetup.TlsSetup && why.fault == TlsFault.NotBuiltYet
                }
            assertEquals(onTheList, said.map { it.name })
        }
}
